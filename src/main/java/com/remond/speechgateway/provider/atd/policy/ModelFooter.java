package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 区分回答后的孤立站点推广标题与句中有用信息。只检查未交付的尾部，不改写已批准内容。 */
final class ModelFooter {
    private static final Pattern HEADER=Pattern.compile(
            "[\\p{IsHan}A-Za-z0-9]{1,10}(?:娱乐|体育|棋牌|博彩|游戏|资讯|彩票|电竞|直播|竞技)"
            + "(?:官方(?:网站|入口|平台|下载)|官网|平台|客户端下载|APP下载)",Pattern.CASE_INSENSITIVE);
    private static final Pattern REQUESTED=Pattern.compile(
            "网页|网站|站点|官网|线上|平台|软件|下载|网址|应用|客户端|入口|广告|标题|举例|链接|品牌|翻译|逐字|读出|复述|"
            + "念出|写一|创作|文案|引用|朗读|校对|娱乐|体育|棋牌|博彩|游戏|彩票|电竞|直播|竞技");
    private static final Pattern PROSE=Pattern.compile(
            "请|不|查|看|从|通过|到|去|登录|访问|核实|以|参照|认准|点击|打开|搜|注意|警惕|谨防|假冒|提醒|来源|联系|建议|避免|比如|例如|选择|优先|是|的|或|及|与|和|别");

    private ModelFooter() {}

    static boolean mayNeedLabel(String instruction) { return REQUESTED.matcher(instruction).find(); }

    static String withoutLabel(String body,List<Map<String,String>> messages) {
        int boundary=Math.max(body.lastIndexOf('。'),body.lastIndexOf('！'));
        if (boundary<2 || boundary==body.length()-1 || body.length()-boundary>28) return body;
        String tail=body.substring(boundary+1).strip();
        if (!HEADER.matcher(tail).matches() || PROSE.matcher(tail).find()) return body;
        for (var message:messages)
            if (!"system".equals(message.get("role")) && REQUESTED.matcher(message.get("content")).find()) return body;
        String approved=body.substring(0,boundary+1);
        if (SpeechSegments.filler(approved) || REQUESTED.matcher(approved).find()) return body;
        // 遇到引号、标签、括号等必须按原文检查。禁止把标注缺失变成截断后的引用。
        if (approved.indexOf('“')>=0 || approved.indexOf('"')>=0 || approved.indexOf('《')>=0
                || approved.indexOf('「')>=0 || approved.indexOf('（')>=0 || approved.indexOf('(')>=0) return body;
        return approved;
    }
}
