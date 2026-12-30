package com.remond.speechgateway.provider.atd.policy;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** 转写把一个口述量拆成多个数时，只请求复核。禁止直接拼数、丢掉尾数或推算业务结果。 */
final class SpokenQuantity {
    private static final String NUM="[0-9零〇一二三四五六七八九两十百千万]";
    private static final String DIGIT="[0-9零〇一二三四五六七八九两]";
    private static final String BREAK="[,、。\\s]{1,4}";
    private static final String COUNT_UNIT="(?:个|张|台|套|件|本|支|箱|包|把|只|双|块|卷|条|辆|盆|盏|袋)";
    private static final String LENGTH="(?:公里|千米|厘米|毫米|公分|米|尺)";
    private static final Pattern COUNT=Pattern.compile(
            "(?:总共|一共|共计|合计|有|数量(?:为|是)?|需要|准备|买了|收到|发了|要装|还剩|大约)"
            + NUM+"{0,8}(?:十|百|千|[1-9]0)"+BREAK+DIGIT+COUNT_UNIT+"(?!是|为|都|已|还|没|放在|拿去|发给|另|给|留给|属于)");
    private static final Pattern MEASURE=Pattern.compile(
            "(?:长|宽|高|深|距离|厚度|尺寸|长度|宽度|高度|测得|量出|量到)(?:度|大约|约|为|有|是|共|大概){0,3}"
            + NUM+"{0,8}(?:十|百|千|[1-9]0)"+BREAK+NUM+"{1,3}"+LENGTH);
    private static final Pattern FRACTION=Pattern.compile(
            NUM+"{1,7}"+LENGTH+BREAK+DIGIT+"(?=$|[。!? ,]|应该|要买|够不够|怎么|行吗|合适吗)");
    private static final Pattern MULTIPLE=Pattern.compile(
            "各有|分别|两种|有的|一组|一排|一箱|每[一组排箱]|分成|比如|例如|剩下|另外|改成|不是|说错|不对|或者|翻译|逐字");

    // 整数量刚好说完又停顿时，短窗和整窗对后半句的第一个音节可能有不同解读。
    private static final Pattern UNIT_BOUNDARY=Pattern.compile(
            "(?:长|宽|高|深|厚|距离|尺寸|测得|量出|量到)(?:度|大约|约|为|有|是|共|大概){0,3}"
            + NUM+"{1,5}"+LENGTH+BREAK+"([^,。!?]{1,28}[, ]?[^。!?]{0,14})[。!?]?$");
    private static final Pattern SIZE_QUERY=Pattern.compile("多[长宽高深厚大]|多少[米厘毫]|尺寸|怎么[选裁量剪切]|够不够|合适吗");
    private static final Pattern TAIL_DIGIT=Pattern.compile("^"+DIGIT+"(?!个|位|人|根|把|只|张|台|件|种|倍|[天月年]|"+NUM+")");
    static final String REPEAT_SIZE="尺寸没听清，请把完整的数字和单位连起来说一遍。";

    private SpokenQuantity() {}

    private static String suffix(String input) {
        if (input==null || input.length()>96) return "";
        String line=Normalizer.normalize(input,Normalizer.Form.NFKC);
        if (MULTIPLE.matcher(line).find()) return "";
        var match=UNIT_BOUNDARY.matcher(line);
        if (!match.find() || !SIZE_QUERY.matcher(match.group(1)).find()) return "";
        String part=compact(match.group(1));
        return part.length()<3 || TAIL_DIGIT.matcher(part).find() ? "" : part;
    }

    static boolean needsCheck(String text) { return !suffix(text).isEmpty(); }

    static boolean conflict(String full,String tail) {
        if (tail==null || tail.length()>64) return false;
        String second=compact(Normalizer.normalize(tail,Normalizer.Form.NFKC));
        if (!TAIL_DIGIT.matcher(second).find() || second.length()<4) return false;
        String main=suffix(full);
        if (main.isEmpty()) return false;
        String common=second.substring(1);
        // 两种读法除首音外必须吻合。任何一个候选都不能越权改写原文或推算尺寸。
        return main.equals(common) || main.substring(1).equals(common);
    }

    private static String compact(String text) { return text.replaceAll("[\\s\\p{P}]+",""); }

    static String clarify(String input) {
        String text=Normalizer.normalize(input,Normalizer.Form.NFKC);
        if (MULTIPLE.matcher(text).find()) return "";
        if (MEASURE.matcher(text).find() || FRACTION.matcher(text).find())
            return REPEAT_SIZE;
        if (COUNT.matcher(text).find())
            return "总数没听清，请把数量和单位连起来说一遍。";
        return "";
    }
}
