package com.remond.speechgateway.diagnostics;

import java.util.Set;
import java.util.regex.Pattern;

/** 保存摘要前抑制常见敏感字段。只接受最终来电转写和已发完分句，绝不接受音频、指令、请求头。 */
final class DiagnosticText {
    private DiagnosticText() {}
    private static final Set<String> LABELS=Set.of("reason","stage","phase","type","status","outcome","mode",
            "action","trigger","codec","source","state","finish","preview","intent","code","tokenType",
            "book","scene","target","event","detail","run");
    private static final Pattern SECRET=Pattern.compile(
            "(?iu)密码|口令|密钥|验证码|身份证|护照|银行卡|信用卡|手机号|家庭住址|收件地址|地址是|我叫|我是.{1,12}本人|"
            + "收件人|账号|帐号|开户行|社保卡|诊断书|病历|token|bearer|pass(word|code)|secret|api[ _-]?key|sk-");
    private static final Pattern NUMBER=Pattern.compile(
            "(?:[0-9０-９零〇一二三四五六七八九幺][\\s.．-]?){5,}[0-9０-９零〇一二三四五六七八九幺Xx]");
    private static final Pattern EMAIL=Pattern.compile("(?i)[^\\s，。；]{1,80}@[^\\s，。；]{1,100}");
    private static final Pattern ADDRESS=Pattern.compile("(?i)https?://[^\\s，。；]+|(?:\\d{1,3}\\.){3}\\d{1,3}");
    static boolean label(String key){return LABELS.contains(key);}
    static String excerpt(String text) {
        if (text.length()>4096 || SECRET.matcher(text).find()) return "〔敏感内容已隐藏〕";
        String value=text.strip().replaceAll("[\\p{Cntrl}\\p{Cf}]"," ");
        value=EMAIL.matcher(value).replaceAll("〔邮箱〕");
        value=ADDRESS.matcher(value).replaceAll("〔地址〕");
        value=NUMBER.matcher(value).replaceAll("〔号码〕");
        return value.length()>480?value.substring(0,480)+"…":value;
    }
}
