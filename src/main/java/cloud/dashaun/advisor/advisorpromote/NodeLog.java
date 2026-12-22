package cloud.dashaun.advisor.advisorpromote;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.agent.graph.NodeEvent.NodeStartedEvent;
import org.springframework.ai.agent.graph.NodeListener;
import org.springframework.stereotype.Component;

/**
 * Logs the route each pull request takes through the graph.
 */
@Component
class NodeLog implements NodeListener {

    private static final Logger log = LoggerFactory.getLogger(NodeLog.class);

    @Override
    public void onNodeStarted(NodeStartedEvent event) {
        if (event.input() instanceof PrEvaluationState state) {
            log.info("{}#{} entered {}", state.repository().slug(), state.prNumber(), event.node());
        }
    }

}
