package cloud.dashaun.advisor.verification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Reads the two things about a built jar that decide how it must be staged: whether it is
 * an executable Spring Boot jar at all, and which Java version its bytecode needs.
 */
@Component
public class JarInspector {

	private static final Logger log = LoggerFactory.getLogger(JarInspector.class);

	/** Class file major version 45 is Java 1.1; every later release adds one. */
	private static final int CLASS_MAJOR_BASE = 44;

	private static final String BOOT_CLASSES = "BOOT-INF/classes/";

	public boolean isExecutableBootJar(Path jar) {
		try (JarFile jf = new JarFile(jar.toFile())) {
			Manifest mf = jf.getManifest();
			if (mf == null)
				return false;
			return mf.getMainAttributes().getValue("Spring-Boot-Version") != null
					&& mf.getMainAttributes().getValue("Main-Class") != null;
		}
		catch (IOException e) {
			return false;
		}
	}

	/**
	 * The Java version the application's own bytecode requires, read from a class under
	 * {@code BOOT-INF/classes/}.
	 *
	 * <p>
	 * This is deliberately not the manifest's {@code Build-Jdk-Spec}, which records the
	 * JDK that ran the build rather than the release it targeted - a jar built on JDK 25
	 * with {@code --release 17} reports 25 there but runs perfectly on a 17 runtime. The
	 * class file's own major version is the number the JVM actually enforces, and it is
	 * the number that decides whether staging succeeds or dies with
	 * {@code UnsupportedClassVersionError}.
	 *
	 * <p>
	 * Only the application's classes are read, never {@code BOOT-INF/lib/}: a dependency
	 * compiled for a newer release than the application is a problem for that dependency,
	 * not a reason to demand a newer JRE for everything.
	 */
	public Optional<Integer> requiredJavaVersion(Path jar) {
		try (JarFile jf = new JarFile(jar.toFile())) {
			Enumeration<JarEntry> entries = jf.entries();
			int highest = 0;
			int read = 0;
			while (entries.hasMoreElements() && read < 50) {
				JarEntry e = entries.nextElement();
				String name = e.getName();
				if (!name.startsWith(BOOT_CLASSES) || !name.endsWith(".class"))
					continue;
				// module-info and package-info can be compiled to a different release
				// than the rest, so they are not representative.
				if (name.endsWith("module-info.class") || name.endsWith("package-info.class"))
					continue;
				Optional<Integer> major = majorVersion(jf, e);
				if (major.isEmpty())
					continue;
				read++;
				highest = Math.max(highest, major.get());
			}
			if (highest == 0) {
				log.warn("no application classes found in {}; leaving the JRE to the buildpack default", jar);
				return Optional.empty();
			}
			return Optional.of(highest - CLASS_MAJOR_BASE);
		}
		catch (IOException e) {
			log.warn("could not inspect {}: {}", jar, e.getMessage());
			return Optional.empty();
		}
	}

	private static Optional<Integer> majorVersion(JarFile jf, JarEntry entry) {
		try (InputStream in = jf.getInputStream(entry); DataInputStream data = new DataInputStream(in)) {
			if (data.readInt() != 0xCAFEBABE)
				return Optional.empty();
			data.readUnsignedShort(); // minor
			return Optional.of(data.readUnsignedShort());
		}
		catch (IOException e) {
			return Optional.empty();
		}
	}

}
