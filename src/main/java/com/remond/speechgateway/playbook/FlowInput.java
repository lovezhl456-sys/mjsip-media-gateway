package com.remond.speechgateway.playbook;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** 只解析已提交的有限意图，不接受用户或模型指定的跳转目标。 */
final class FlowInput {
    private static final Pattern PUNCTUATION = Pattern.compile("[\\s，。、！？！,.!?：:、-]+");
    private static final String NUMERALS = "零一二三四五六七八九";
    private FlowInput() {}

    static String compact(String text) {
        if (text == null || text.length() > 256) return "";
        return PUNCTUATION.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("");
    }

    static String intent(String text) {
        if (text.matches("(?:请|麻烦|帮我|我要|我想|给我|请帮我|我想要){0,4}(?:转接?|找|接通|叫)?(?:人工|客服|坐席|人工客服|人工服务)(?:谢谢|吧|一下)?"))
            return "intent_human";
        if (text.matches("(?:您好|你好|请|麻烦|帮我|我要|我想|请帮我|我想要|我|要){0,4}(?:(?:查|查询|看看|查查|看)(?:一?下|查)?(?:我的|这个|这笔|一下)?(?:订单|快递|单号|物流)(?:状态|进度|信息)?|查单|订单查询)(?:吧|谢谢)?"))
            return "intent_query_order";
        if (text.matches("(?:麻烦|请|帮我|我要|我想|请帮我|我想要|我|要|模拟){0,4}(?:预约|订位|订座|订餐|订桌|预订|改约|修改预约|改时间)(?:一下|吧)?"))
            return "intent_booking";
        return "";
    }

    static boolean restart(String text) {
        return text.matches("(?:不对|错了|重来|重新输入|重新查|换一单|换个订单|重新来|我说错了)(?:重来|查另一个|换一个|重新查|重新输入)?|(?:我想|我要)?(?:换|查)(?:另)?一?(?:个|笔|张)(?:订单)?");
    }

    static boolean cancel(String text) {
        return text.matches("(?:请|我要|帮我)?(?:取消|返回|算了|不要了|不用了|不查了|不订了|不约了|回到?主菜单|返回菜单|撤销预约|取消预约|取消查询|放弃)(?:吧|了)?");
    }

    static boolean confirm(String text) {
        return text.matches("(?:我|我已)?确认(?:提交|预约|办理)(?:吧)?");
    }

    static String digits(String text) {
        String value = text.replaceFirst("^(?:我的)?(?:订单号|单号|号码|尾号|后六位)?(?:为|是)?", "")
                .replace('幺', '一').replace('两', '二').replace('〇', '零');
        if (value.length() > 18) return "";
        StringBuilder result = new StringBuilder();
        for (char c : value.toCharArray()) {
            int n = c >= '0' && c <= '9' ? c - '0' : NUMERALS.indexOf(c);
            if (n < 0) return "";
            result.append(n);
        }
        return result.toString();
    }
}
