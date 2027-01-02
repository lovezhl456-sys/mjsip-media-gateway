package com.remond.speechgateway.playbook;

import java.util.Set;

/** 剧本运行时只接收启用剧本的分机，不持有后端或供应商配置。 */
@FunctionalInterface
public interface PlaybookRoutes {
    Set<String> playbookNumbers();
}
