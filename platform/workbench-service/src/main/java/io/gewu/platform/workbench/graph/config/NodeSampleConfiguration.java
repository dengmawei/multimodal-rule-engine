package io.gewu.platform.workbench.graph.config;

import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.GraphDraftStore;
import io.gewu.platform.workbench.graph.domain.GraphSaveStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name={"gewu.debug-sessions.enabled","gewu.graph-workbench.enabled"},havingValue="true")
public class NodeSampleConfiguration {
  @Bean
  NodeSamplePlanning nodeSamplePlanning(GraphDraftStore drafts, GraphSaveStore saves,
      PackageGraphClient packages, GraphWorkbenchService workbench) {
    return new NodeSamplePlanning(drafts,saves,packages,workbench);
  }
}
