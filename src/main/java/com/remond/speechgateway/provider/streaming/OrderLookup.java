package com.remond.speechgateway.provider.streaming;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** Per-call state for the local order lookup demonstration. */
final class OrderLookup {
    static final String INTRO = "欢迎使用订单查询。请输入订单号的后六位，或完整十三位，再按井号确认。"
            + "也可以直接逐位说出订单号。按星号可以清空按键输入。";
    private static final String DEMO_ORDER = "2026111907042";
    private static final String DIGITS = "零一二三四五六七八九";
    private static final Pattern PREFIX = Pattern.compile(
            "^(?:请帮我|帮我|我要)?(?:查询|查一下|查)?(?:我的)?(?:订单编号|订单号码|订单号|订单)?"
                    + "(?:的)?(?:后[六6]位|(?:全|完整)?(?:13|十三)位)?(?:是|为)?");

    enum Outcome { FOUND, NOT_FOUND, INVALID_LENGTH }
    record Result(Outcome outcome, int digits, String reply) {}

    private final StringBuilder keypad = new StringBuilder(14);

    Result key(String digit) {
        if ("*".equals(digit)) {
            keypad.setLength(0);
        } else if ("#".equals(digit)) {
            if (keypad.isEmpty()) {
                return null;
            }
            String value = keypad.toString();
            keypad.setLength(0);
            return lookup(value);
        } else if (digit.length() == 1 && digit.charAt(0) >= '0' && digit.charAt(0) <= '9' && keypad.length() < 14) {
            keypad.append(digit);
        }
        return null;
    }

    Result spoken(String text) {
        if (!keypad.isEmpty()) {
            return null;
        }
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .replaceAll("[\\p{Z}\\s\\p{P}]", "");
        normalized = PREFIX.matcher(normalized).replaceFirst("");
        var digits = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char symbol = normalized.charAt(i);
            if (symbol >= '0' && symbol <= '9') {
                digits.append(symbol);
                continue;
            }
            int value = switch (symbol) {
                case '〇', '洞' -> 0;
                case '幺' -> 1;
                case '两' -> 2;
                default -> DIGITS.indexOf(symbol);
            };
            if (value < 0) {
                return lookup("");
            }
            digits.append(value);
        }
        return lookup(digits.toString());
    }

    private Result lookup(String value) {
        int length = value.length();
        if (length != 6 && length != 13) {
            return new Result(Outcome.INVALID_LENGTH, length,
                    "请重新输入后六位或完整十三位订单号。按键后按井号确认，口述请逐位报出。");
        }
        if (length == 13 ? value.equals(DEMO_ORDER) : DEMO_ORDER.endsWith(value)) {
            return new Result(Outcome.FOUND, length,
                    "查到了。订单尾号九零七零四二，正在配送，预计下午三点半送达。");
        }
        return new Result(Outcome.NOT_FOUND, length, "没有查到这个订单。请核对订单号后重新输入。");
    }
}
