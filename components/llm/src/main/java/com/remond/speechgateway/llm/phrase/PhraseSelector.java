package com.remond.speechgateway.llm.phrase;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/** 本地短语选择器。只允许返回调用方的候选或空，不拥有播放权。 */
public interface PhraseSelector extends AutoCloseable {
    Optional<String> select(String text, List<String> choices) throws IOException;
    void cancel();
    @Override void close();
}
