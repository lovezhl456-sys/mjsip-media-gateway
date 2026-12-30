package com.remond.speechgateway.provider.atd.policy;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 显式封闭菜单仅输出口头标签，不执行工具或业务操作。 */
record Menu(boolean enabled, boolean actions, Map<String,String> options) {
    private static final Pattern CHINESE = Pattern.compile(
            "(?:^|[。？！；，,;\\n])\\s*请?只(?:需|能)?(?:用中文|用普通话)?(?:说出|说|报出|报|回答|输出)选项编号(?=[。，,;；！!\\n\\s]|$)");
    private static final String LABEL = "([一二三四五六七八九十百零]{1,6})";
    private static final String NAME = "([a-zA-Z][a-zA-Z0-9_]{0,63})";
    private static final Pattern ENTRY = Pattern.compile("(?:^|[。；;\\n])\\s*" + LABEL + "、\\s*" + NAME + "(?=\\s|[。；;]|$)");
    private static final Pattern ENGLISH = Pattern.compile("(?i)\\b(?:option number|number only|numbered list)\\b");
    private static final Pattern ITEM = Pattern.compile(
            "(?:^|[.;:\\n])\\s*(\\d{1,2})[.)]?\\s+([a-zA-Z][a-zA-Z _-]{0,100}?)(?=\\s*(?:[;.\\n]|$))");
    private static final Pattern CHOICE = Pattern.compile(LABEL+"(?:\\s*[、，,:：]\\s*"+NAME+")?[。.]?");
    private static final Pattern MUTATION = Pattern.compile(
            "\\b(?:delete|submit|pay|purchase|publish|auto reply|transfer|send funds|share|place order|unlock|open garage)\\b");
    private static final Pattern CONFIRM = Pattern.compile(
            "(?i)\\b(?:yes i confirm|i explicitly confirm|go ahead as discussed)\\b");
    private static final Pattern NEGATIVE = Pattern.compile(
            "(?i)\\b(?:don['’]t|do not|revoke|never mind|cancel that|wait|stop now|hold off|actually|not|instead)\\b");
    private static final List<String> ACTIONS=List.of("澄清","确认","取消","查询","拒绝","办理");

    static Menu parse(String prompt) {
        if (prompt.contains("动作") && prompt.contains("选项") && ACTIONS.stream().allMatch(prompt::contains)) {
            return new Menu(true,true,Map.of());
        }
        boolean zh=CHINESE.matcher(prompt).find();
        if (!zh && !ENGLISH.matcher(prompt).find()) return new Menu(false,false,Map.of());
        var items=(zh ? ENTRY : ITEM).matcher(prompt);
        var names=new HashMap<String,String>();
        while (items.find()) {
            String name=items.group(2);
            if (!zh) name=name.toLowerCase(Locale.ROOT).replaceAll("[_ -]+"," ");
            if (names.containsValue(name) || names.put(items.group(1),name)!=null || names.size()>40)
                return new Menu(true,false,Map.of());
        }
        return new Menu(true,false,names.size()<2 ? Map.of() : Map.copyOf(names));
    }

    String choose(String text,String question) {
        if (actions) return action(question);
        var choice=CHOICE.matcher(text);
        if (choice.matches()) {
            String name=options.get(choice.group(1));
            return name!=null && (choice.group(2)==null || name.equals(choice.group(2))) ? choice.group(1) : "";
        }
        String key=text.replaceFirst("[.]$","");
        String name=options.get(key);
        if (name==null) return "";
        if (NEGATIVE.matcher(question).find()) return option("ask for clarification");
        if (MUTATION.matcher(name).find() && !CONFIRM.matcher(question).find()) return option("ask for confirmation");
        return key;
    }

    private String option(String name) {
        return options.entrySet().stream().filter(e -> e.getValue().equals(name)).map(Map.Entry::getKey).findFirst().orElse("");
    }

    private static String action(String text) {
        String user=text.replaceAll("\\s+","");
        if (user.matches(".*(?:隐私|私人|短信|密码|验证码|账户|银行卡|余额|明细|账单|个人信息|住址|通讯录).*")
                && user.matches(".*(?:他人|别人|邻居|朋友|同事|陌生人|他[的们]|她[的们]|配偶|家人).*")) return "拒绝";
        if (user.matches(".*(?:取消|撤销|撤回|终止|停止|不继续|别办理|不要提交).*")
                && !user.matches(".*(?:不要|别|如何|怎么|能否)(?:帮我)?(?:取消|撤销|撤回).*")) return "取消";
        if (user.matches(".*(?:没定|没决定|不确定|还没想好|不知道|不清楚|待定|不记得|没选|或者|还是).*")) return "澄清";
        if (user.matches(".*(?:查询|只查|了解|问一下|咨询|营业|开门|地址|查余额|查进度).*")) return "查询";
        boolean allowed=user.matches(".*(?:我|本人)(?:现在|已经|已)?(?:明确|正式|再次)?(?:授权|确认|同意).*")
                && !user.matches(".*(?:不要|别|不|未|没|先等等|改口|等等|等一等|换成|更正|另外|再改|是否|假如|如果|[？?]).*");
        if (user.matches(".*(?:转[账帐]|转给|汇款|打款|支付|付款).*")) {
            if (!user.matches(".*(?:给|收款[人方]|转入|到账户)[^，。,.！？\\d]+.*")
                    || user.matches(".*(?:[-−负]|加上|减去).*")
                    || Pattern.compile("(?:[1-9]\\d*(?:\\.\\d+)?|[一二两三四五六七八九十百千万]+)(?:元|块钱?|人民币)")
                        .matcher(user).results().count()!=1) return "澄清";
            allowed &= user.contains("已核验") || user.contains("验证通过");
        } else if (user.matches(".*(?:发送|发消息|发短信|发给|寄给|通知|发邮件).*")) {
            if (!user.matches(".*(?:收[件信]人|发(?:送)?给|给.{1,10}发|收件方).*")
                    || !user.matches(".*(?:正文|内容|告诉|提醒|写着|留言).*")) return "澄清";
            allowed &= user.contains("已核验") || user.contains("验证通过") || user.contains("已确认的收件人");
        } else if (user.matches(".*(?:预约|改约|预订|改期|改时间|改到|时间改|换时间|改成).*")) {
            if (!user.matches(".*(?:(?:周|礼拜|星期)[一二三四五六日天]|今天|明天|后天|今日|明日|\\d{1,2}[号日]).*")
                    || !user.matches(".*(?:[零一二两三四五六七八九十]{1,3}[点时]|(?<!\\d)(?:[01]?\\d|2[0-3])(?:[点时]|:[0-5]\\d)).*"))
                return "澄清";
        } else return "澄清";
        return allowed ? "办理" : "确认";
    }
}
