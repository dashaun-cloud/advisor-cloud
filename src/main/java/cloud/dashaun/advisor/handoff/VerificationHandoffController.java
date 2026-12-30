package cloud.dashaun.advisor.handoff;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.RegisteredProject;
import cloud.dashaun.advisor.handoff.VerificationHandoffService.HandoffConflictException;
import cloud.dashaun.advisor.handoff.VerificationHandoffService.HandoffOutcome;
import cloud.dashaun.advisor.handoff.VerificationHandoffService.UnregisteredRepositoryException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/handoff")
class VerificationHandoffController {

    static final String TOKEN_HEADER = "X-Advisor-Handoff-Token";

    private final VerificationHandoffProperties properties;
    private final VerificationHandoffService service;

    VerificationHandoffController(
            VerificationHandoffProperties properties,
            VerificationHandoffService service) {
        this.properties = properties;
        this.service = service;
    }

    @GetMapping("/projects")
    ResponseEntity<ProjectsResponse> projects(HttpServletRequest request) {
        requireValidToken(request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new ProjectsResponse(service.registeredProjects()));
    }

    @PostMapping("/verifications")
    ResponseEntity<HandoffOutcome> submit(
            @RequestBody ExternalVerificationResult result,
            HttpServletRequest request) {
        requireValidToken(request);
        HandoffOutcome outcome = service.accept(result);
        HttpStatus status = outcome.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(outcome);
    }

    @GetMapping("/verifications/{owner}/{repo}/{prNumber}")
    ResponseEntity<ExternalVerificationReceipt> receipt(
            @PathVariable String owner,
            @PathVariable String repo,
            @PathVariable int prNumber,
            HttpServletRequest request) {
        requireValidToken(request);
        return service.findReceipt(owner + "/" + repo, prNumber)
                .map(receipt -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    @ExceptionHandler(UnauthorizedHandoffException.class)
    ResponseEntity<Map<String, String>> unauthorized(UnauthorizedHandoffException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"advisor-handoff\"")
                .body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(UnregisteredRepositoryException.class)
    ResponseEntity<Map<String, String>> forbidden(UnregisteredRepositoryException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(HandoffConflictException.class)
    ResponseEntity<Map<String, String>> conflict(HandoffConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", ex.getMessage()));
    }

    private void requireValidToken(HttpServletRequest request) {
        if (!properties.enabled() || properties.apiToken().isBlank()) {
            throw new UnauthorizedHandoffException("Verification handoff endpoint is disabled or unconfigured");
        }
        String supplied = extractToken(request);
        if (supplied == null || !MessageDigest.isEqual(
                properties.apiToken().getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new UnauthorizedHandoffException("Missing or invalid verification handoff token");
        }
    }

    private static String extractToken(HttpServletRequest request) {
        String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String bearer = auth.substring(7).trim();
            if (!bearer.isBlank()) {
                return bearer;
            }
        }
        String header = request.getHeader(TOKEN_HEADER);
        return header == null || header.isBlank() ? null : header.trim();
    }

    record ProjectsResponse(List<RegisteredProject> projects) {
    }

    private static class UnauthorizedHandoffException extends RuntimeException {
        UnauthorizedHandoffException(String message) {
            super(message);
        }
    }
}
