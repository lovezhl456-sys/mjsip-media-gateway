package com.remond.speechgateway.provider.atd;

/** 同一通话队列上的判轮命令。输入窗口、确认和让话共享同一个时钟。 */
interface TurnSink {
    default long inputTime() { return 0; }
    default long ordinaryVersion(String text) { return -1; }
    default boolean closingReaction(long onset,String text) { return false; }
    default boolean quietSince(long lastSpeech) { return false; }
    default boolean speechStarting() { return false; }
    default boolean faintSpeechStarting() { return false; }
    default boolean checkAddress() { return false; }
    default boolean vadSupportsPause() { return false; }
    default Addressee.Target target(String text) { return Addressee.Target.UNKNOWN; }
    default boolean softEnding() { return false; }
    default long commitVersion(String text) { return ordinaryVersion(text); }
    default void checkVoiceAfter(long delayMs,Runnable task) { task.run(); }
    default void cancelVoiceCheck() {}
    boolean replying();
    boolean audible();
    default boolean bodyStarted() { return audible(); }
    boolean interruptReply(String reason);
    void listen(long epoch, long fromMs);
    default void listenWeak(long epoch,long fromMs) { listen(epoch,fromMs); }
    void recognize(long epoch, long endMs, boolean terminal);
    void resumeRecognition(long epoch);
    default void endWindow(long epoch) {}
    void prepare(long epoch, String text);
    void discard(long epoch);
    void commit(long epoch, String text, boolean reuse);
    default void clarifyMeasurement(long epoch,String text) { commit(epoch,text,false); }
    void trace(String kind, long value);
    void waitForUser();
}
