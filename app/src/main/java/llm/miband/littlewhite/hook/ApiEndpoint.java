package llm.miband.littlewhite.hook;

import java.net.URI;
import java.util.Locale;

public final class ApiEndpoint {
    private ApiEndpoint() {}
    public static final String GO = "https://opencode.ai/inference/go/openai/v1";

    public static String resolve(String input, String path, boolean append) {
        String url = input.trim();
        if (!append) return url;
        int end = url.length();
        for (char c : new char[]{'?', '#'}) {
            int i = url.indexOf(c);
            if (i >= 0) end = Math.min(i, end);
        }
        String base = url.substring(0, end).replaceAll("/+$", "");
        String suffix = path.substring("/v1".length());
        if (!base.endsWith(suffix)) base += base.endsWith("/v1") ? suffix : path;
        return base + url.substring(end);
    }

    private static String host(String url) {
        try {
            String host = URI.create(url.trim()).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) { return ""; }
    }

    public static boolean deepSeek(String url) {
        return "api.deepseek.com".equals(host(url));
    }
    public static boolean openCode(String url) {
        return "opencode.ai".equals(host(url));
    }
    public static String hint(int code) {
        switch (code) {
            case 400: case 422: return "检查模型 ID、参数及接口类型";
            case 401: return "检查当前工作区的 API Key";
            case 403: return "检查模型权限和区域设置";
            case 404: return "检查接口路径和模型 ID";
            case 429: return "检查额度和请求频率";
            default: return "请查看服务端错误信息";
        }
    }
}
