package com.remond.speechgateway.digits;

import java.util.Set;

/** 每次收号一个有界输入窗口。上层场景拥有超时令牌、重试预算和跳转权限。 */
public final class DigitCollector {
    public record Rule(String field,Set<Integer> lengths,boolean automatic,boolean starClears,boolean ignoreEmpty) {
        public Rule {
            lengths=Set.copyOf(lengths);
            if (lengths.isEmpty() || lengths.stream().anyMatch(n->n<1 || n>18) || (automatic && lengths.size()!=1))
                throw new IllegalArgumentException("自动完成只接受一个确定位数，按井号可选择多个位数");
        }
        public boolean valid(String value) {
            return value!=null && lengths.contains(value.length()) && value.matches("[0-9]+");
        }
        public int max() { return lengths.stream().mapToInt(Integer::intValue).max().orElseThrow(); }
    }
    public enum State { MORE, CLEAR, BACK, IGNORE, COMPLETE, INVALID }
    public record Input(State state,String value) {
        @Override public String toString() { return state+"("+value.length()+")"; }
    }
    private final Rule rule;
    private final StringBuilder buffer=new StringBuilder(19);
    private final int max;
    public DigitCollector(Rule rule) { this.rule=rule; max=rule.max(); }
    public boolean isEmpty() { return buffer.isEmpty(); }
    public void reset() { buffer.setLength(0); }
    public Input key(String key) {
        if ("*".equals(key)) {
            reset();
            return new Input(rule.starClears?State.CLEAR:State.BACK,"");
        }
        if ("#".equals(key)) {
            if (isEmpty() && rule.ignoreEmpty) return new Input(State.IGNORE,"");
            return finish();
        }
        if (key==null || !key.matches("[0-9]")) return new Input(State.IGNORE,"");
        // 多存一位标记溢出，禁止把超长输入截成有效前缀。
        if (buffer.length()<=max) buffer.append(key);
        return rule.automatic && buffer.length()==max ? finish() : new Input(State.MORE,"");
    }
    private Input finish() {
        String value=buffer.toString();
        reset();
        return new Input(rule.valid(value)?State.COMPLETE:State.INVALID,value);
    }
}
