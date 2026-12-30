package com.remond.speechgateway.service;

import com.remond.speechgateway.provider.SpeechBackend;
import java.util.function.Function;

/** 由接入层选择另一套本机语音服务。普通电话和未匹配路由继续走原有语音流水线。 */
public interface BrowserPeer {
    Function<SpeechBackend.Output, SpeechBackend> endpoint(String id, SessionCreateCommand request);
}
