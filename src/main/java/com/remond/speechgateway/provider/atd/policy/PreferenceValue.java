package com.remond.speechgateway.provider.atd.policy;

import java.util.regex.Pattern;

/** 同一条件有多个常见口述和书写形式。只用于比较，原转写、时段和对外话术保持原样。 */
public final class PreferenceValue {
    private static final String DIGITS="零一二三四五六七八九";
    private static final Pattern DIGITAL_CLOCK=Pattern.compile("(?<![0-9])([0-9]{1,2})[:：]([0-5][0-9])(?![0-9])");
    private static final Pattern NUMBER=Pattern.compile("(?<![0-9])[0-9]{1,2}(?![0-9])");
    private static final Pattern AFTERNOON=Pattern.compile("(?:下午|傍晚|晚上)([一二三四五六七八九]|十一?)(?=点)");
    private static final Pattern PERSON=Pattern.compile("(?<=[零一二三四五六七八九十])(?:个人|位(?!置))");
    private static final Pattern MINUTE=Pattern.compile("(?:半|[一三]刻|[零一二三四五六七八九十]{1,3}分)");
    private PreferenceValue() {}

    public static boolean same(String a,String b) {
        return a.equals(b) || normalize(a).equals(normalize(b));
    }

    static String normalize(String text) {
        String words=text.replace("星期","周").replace("礼拜","周").replace("周天","周日").replace('两','二');
        words=DIGITAL_CLOCK.matcher(words).replaceAll(m->{
            int minute=Integer.parseInt(m.group(2));
            return number(Integer.parseInt(m.group(1)))+"点"+(minute==0?"":number(minute)+"分");
        });
        words=NUMBER.matcher(words).replaceAll(m->number(Integer.parseInt(m.group())));
        // 只有明确的午后时段才等价于 13 至 23 点。不猜中午、午夜和没有时段的钟点。
        words=AFTERNOON.matcher(words).replaceAll(m->{
            String hour=m.group(1);
            int h=switch (hour) {
                case "十" -> 10;
                case "十一" -> 11;
                default -> DIGITS.indexOf(hour);
            };
            return number(h+12);
        });
        words=words.replace("点三十分","点半").replace("点一刻","点十五分").replace("点三刻","点四十五分");
        return PERSON.matcher(words).replaceAll("人");
    }

    private static String number(int v) {
        if (v<10) return DIGITS.substring(v,v+1);
        return (v<20?"":String.valueOf(DIGITS.charAt(v/10)))+"十"
                +(v%10==0?"":String.valueOf(DIGITS.charAt(v%10)));
    }

    // 三人和十三人、周四和下周四、三点和三点半不能按子串判定为同一条件。
    static boolean contains(String normalized,String value) {
        for (int i=normalized.indexOf(value);i>=0;i=normalized.indexOf(value,i+1)) {
            if (i>0 && numeral(value.charAt(0)) && numeral(normalized.charAt(i-1))) continue;
            if (i>0 && value.startsWith("周") && "上下本这".indexOf(normalized.charAt(i-1))>=0) continue;
            int end=i+value.length();
            if (value.endsWith("点") && MINUTE.matcher(normalized).region(end,normalized.length()).lookingAt()) continue;
            return true;
        }
        return false;
    }

    private static boolean numeral(char c) {return c=='十' || DIGITS.indexOf(c)>=0;}
}
