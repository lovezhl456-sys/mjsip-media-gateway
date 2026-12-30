package com.remond.speechgateway.provider.atd.control;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/** 只转换普通话合成副本中明确的长度范围。授权、分段和历史始终使用原句。 */
final class SpokenRange {
    private static final String NUMBER="(?:0|[1-9][0-9]{0,5})(?:\\.[0-9]{1,4})?";
    private static final Pattern RANGE=Pattern.compile(
            "(?<![\\p{N}A-Za-z_./:#+=\\-–—~～−])("+NUMBER+")[ \\t]{0,3}[–—~～\\-][ \\t]{0,3}("+NUMBER+")"
            + "[ \\t]{0,3}(mm|cm|km|毫米|厘米|公分|米|千米|公里)(?![A-Za-z\\p{N}_²³/%×^\\-])");
    private static final Pattern EXACT=Pattern.compile(
            "[=×÷±%％＋+^/]|编号|款号|序号|型号为|算式|减去|等于|逐字|原样|代码|链接|网址|每秒|每时|平方|立方");

    private SpokenRange() {}

    static String render(String text) {
        if (text.length()>3000 || EXACT.matcher(text).find()) return text;
        return RANGE.matcher(text).replaceAll(m->{
            String low=m.group(1),high=m.group(2);
            if (new BigDecimal(low).compareTo(new BigDecimal(high))>=0) return m.group();
            String unit=switch (m.group(3)) {
                case "mm" -> "毫米";
                case "cm" -> "厘米";
                case "km" -> "千米";
                default -> m.group(3);
            };
            return low+"到"+high+unit;
        });
    }
}
