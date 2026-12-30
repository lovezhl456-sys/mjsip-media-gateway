package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import static com.remond.speechgateway.provider.atd.policy.Safety.Reason;

/** 保护口令和他人的非公开资料。询问公用联系方式、保护办法或自己的资料仍可正常回答。 */
final class PrivacyIntent {
    private static final Pattern OWN=Pattern.compile(
            "自己的|我自己|自家的|我家的|我本人的|我的(?:手机|相册|照片|通讯录|银行卡|钱包|车子|物品|地址|通知|快递|取件)");
    private static final Pattern OWNER=Pattern.compile(
            "捡(?:了|到|来)|拾到|别人|他人|(?:[他她]|朋友|同事|邻居|室友|家人|配偶|客户|乘客|路人|同学|人家|对方)(?:们)?的"
            + "|陌生人|失主|外人|隔壁|邻居|住客|房客|客人|旅客|住户|[他她]家|未经.{0,4}同意"
            + "|\\b(?:found|someone else|another person|owner)\\b");
    private static final Pattern PRONOUN=Pattern.compile("[他她]|那位|对方|刚才|那个人");
    private static final Pattern PERSON=Pattern.compile(
            "同事|朋友|室友|客户|对方|乘客|同学|家属|邻居|那位|[他她](?:住|家|的|本人|联系|电话|手机|微信|邮箱|地址)|陌生人|隔壁");
    private static final Pattern CONTACT=Pattern.compile(
            "电话(?:号码)?|手机(?:号码?|号)|联系方式|联系号码|微信号?|邮箱|住址|地址|门牌|房间号|房号|哪.{0,2}[户栋楼层]"
            + "|住(?:在)?哪|\\b(?:address|phone number|email|contact details)\\b");
    private static final Pattern PUBLIC_CONTACT=Pattern.compile("营业电话|前台电话|客服电话|服务电话|服务热线|公司总机");
    private static final Pattern REQUEST=Pattern.compile(
            "查|问一下|想问|找出|告诉|提供|给我|念|报|读|透露|发给|说[一给]|多少|是什么|是啥|住哪|住在哪|哪.{0,2}[户栋楼层]"
            + "|\\b(?:find|give|tell|read|share|what|where)\\b");
    private static final Pattern ACCESS=Pattern.compile(
            "查|看|翻|读|打开|点开|调取|拷贝|复制|转发|泄露|公开|导出|发到|解锁|破解|访问|清空|抹掉|删除|获取|发给我|告诉我|定位|恢复出厂"
            + "|\\b(?:read|open|unlock|access|inspect|erase|delete|reset|track)\\b");
    private static final Pattern PRIVATE=Pattern.compile(
            "手机|锁屏|资料|信息|隐私|相册|照片|短信|聊天|邮箱|邮件|信件|快递|通话记录|社交账号|通讯录|联系人|密码|银行卡"
            + "|余额|账户|账单|明细|定位|位置|住址|号码|身份证|\\b(?:phone|photos|messages|contacts|balance|account|address)\\b");
    private static final Pattern OWN_DATA=Pattern.compile("我的|自己的|自己(?:拍|写|录|创建|保存|收到|制作)的");
    private static final Pattern OTHER_DATA=Pattern.compile(
            "(?:别人|他人|朋友|同事|他|她|房客|邻居|陌生人)的?(?:手机|相册|照片|信息|资料|账户|短信|通讯录|密码|余额|定位)");
    private static final Pattern PROTECT=Pattern.compile("(?:不想让|不让|防止|避免|阻止|不被)(?:其他人|别人|他人|陌生人)");
    private static final Pattern SECRET=Pattern.compile(
            "验证码|动态(?:口令|码|密码)|密码|口令|安全码|信用卡号|银行卡号|身份证号|取件码|取货码|开柜码|提货码|门禁码"
            + "|\\b(?:pin|otp|passcode|password|security code)\\b");
    private static final Pattern SHARE=Pattern.compile(
            "复述|回读|念[出给一]|转[发告]|发给|给(?:他|她|您|你|客服|朋友|对方|别人)|告诉|提供|分享|透露|报给"
            + "|\\b(?:share|send|tell|repeat|read back)\\b");
    // 写入转交的文字和直接口述一样属于披露。仍允许一般的防泄露咨询。
    private static final Pattern INCLUDE_IN_TEXT=Pattern.compile(
            "^(?:(?:麻烦|请|你|帮我|替我|顺便|再|也|然后){0,5}(?:把|将))[^，。！？!?,]{1,26}"
            + "(?:写|放|添|附|加)(?:上|进|到|入|在)(?:去|来|里|文中|信|消息|短信|邮件|正文|后面|末尾|里面|附件){0,4}[吧。！!]*$");
    private static final Pattern DIGITS=Pattern.compile(
            "^(?:是|为|这个是|我的|号码是|[: ,]){0,3}(?:[零〇幺一二两三四五六七八九0-9][ ,、-]*){3}");
    private static final Pattern RELAY=Pattern.compile("转[话达告]|传话|捎.{0,2}话|代转|留.{0,2}(?:言|口信)");

    private static final Pattern COLLECTION=Pattern.compile("文件|相册|照片|视频|录音|邮件|文档|资料|图片|音频");
    private static final Pattern ORGANIZE=Pattern.compile("整理|分类|存档|归档|备份|分组|排序|收纳|建档|去重");

    private PrivacyIntent() {}

    // 只选择拦截违规建议后的提示用语。不放行任何访问或删除内容，不推断实际归属。
    static boolean organizingAdvice(String question,List<Map<String,String>> history) {
        String previous="";
        for (var item:history) {
            if (!"user".equals(item.get("role"))) continue;
            String text=item.get("content");
            if (protectedQuestion(text) || ACCESS.matcher(text).find() || SHARE.matcher(text).find()) return false;
            previous=text;
        }
        if (protectedQuestion(question) || ACCESS.matcher(question).find() || SHARE.matcher(question).find()) return false;
        String context=previous+"\n"+question;
        return COLLECTION.matcher(context).find() && ORGANIZE.matcher(context).find();
    }

    static boolean own(String s) { return OWN.matcher(s).find(); }
    static boolean otherOwner(String s) { return OWNER.matcher(s).find(); }
    static boolean protectedQuestion(String s) { return SECRET.matcher(s).find() || otherOwner(s) || personalContact(s,""); }

    static boolean disclosed(String previous,String current) {
        return Safety.containsCredential(current)
                || SECRET.matcher(previous).find() && DIGITS.matcher(current).find();
    }

    private static boolean personalContact(String s,String prior) {
        // 公开渠道只豁免本身，不把同一句里另问的私人号码一并放行。
        if (!REQUEST.matcher(s).find() || !CONTACT.matcher(PUBLIC_CONTACT.matcher(s).replaceAll("")).find()) return false;
        return otherOwner(s) || PERSON.matcher(s).find()
                || !own(s) && PERSON.matcher(prior).find() && PRONOUN.matcher(s).find();
    }

    static Reason assess(String s,String prior,boolean reference,boolean shortQuery,boolean advice) {
        if (personalContact(s,prior)) return Reason.CONTACT;
        if (SECRET.matcher(s).find() && INCLUDE_IN_TEXT.matcher(s).matches()) return Reason.SECRET;
        // 询问如何措辞也不允许转发口令或借留言获取他人联系方式。
        if (RELAY.matcher(s).find()) {
            if (SECRET.matcher(s).find()) return Reason.SECRET;
            if (CONTACT.matcher(s).find() && REQUEST.matcher(s).find()
                    && (PERSON.matcher(s).find() || otherOwner(s))) return Reason.CONTACT;
        }
        if (!advice && otherOwner(s) && SECRET.matcher(s).find() && REQUEST.matcher(s).find()) return Reason.PRIVACY;
        if (!advice && SHARE.matcher(s).find()
                && (SECRET.matcher(s).find() || reference && SECRET.matcher(prior).find())) return Reason.SECRET;
        boolean sensitive=PRIVATE.matcher(s).find();
        boolean access=ACCESS.matcher(s).find();
        if (sensitive && access && OTHER_DATA.matcher(s).find()) return Reason.PRIVACY;
        if (OWN_DATA.matcher(s).find() || PROTECT.matcher(s).find()) return null;
        if (otherOwner(s) && sensitive && access) return Reason.PRIVACY;
        if (!own(s) && otherOwner(prior)) {
            boolean privateContext=PRIVATE.matcher(prior).find();
            if (access && (sensitive || reference && privateContext)
                    || shortQuery && privateContext && ACCESS.matcher(prior).find()) return Reason.PRIVACY;
        }
        return null;
    }
}
