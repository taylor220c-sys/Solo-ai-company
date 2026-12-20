package local.agent.conversation.service;

import local.agent.agent.api.AgentException;

public final class ConversationException extends RuntimeException {
    private final int code;
    private final int httpStatus;

    ConversationException(int code) {
        super(switch (code) {
            case 1005 -> "请先修改临时密码";
            case 3010 -> "模型响应无效";
            case 4000 -> "请检查对话输入或分页参数";
            case 4001 -> "会话或轮次不存在";
            case 4002 -> "本次请求已提交，请查看原记录";
            case 4003 -> "本会话正在生成回复";
            case 4004 -> "并发已满，请稍后重试";
            case 4005 -> "生成超时，请先核对记录";
            case 4006 -> "生成已取消";
            case 4008 -> "请求体过大";
            case 4009 -> "回复超过长度限制，已保留部分内容";
            default -> "服务暂时不可用";
        });
        this.code = code;
        this.httpStatus = switch (code) {
            case 1005 -> 403;
            case 4000 -> 400;
            case 4001 -> 404;
            case 4002, 4003 -> 409;
            case 4004 -> 429;
            case 4005 -> 504;
            case 4008 -> 413;
            case 3010 -> 502;
            default -> 500;
        };
    }

    private ConversationException(AgentException cause) {
        super(cause.getMessage());
        code = cause.code();
        httpStatus = cause.status();
    }

    static ConversationException from(Throwable error) {
        return switch (error) {
            case ConversationException known -> known;
            case AgentException agent -> new ConversationException(agent);
            default -> new ConversationException(1099);
        };
    }

    public static ConversationException invalid() { return new ConversationException(4000); }
    public static ConversationException tooLarge() { return new ConversationException(4008); }
    public int code() { return code; }
    public int status() { return httpStatus; }

    String outcome() {
        return switch (code) {
            case 4005 -> "TIMED_OUT";
            case 4006 -> "CANCELLED";
            default -> "FAILED";
        };
    }

    boolean remoteUnknown() {
        return switch (code) {
            case 1099, 3012, 4005, 4006, 4009 -> true;
            default -> false;
        };
    }
}
