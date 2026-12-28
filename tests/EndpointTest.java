import llm.miband.littlewhite.hook.ApiEndpoint;

public class EndpointTest {
    static int count;
    static void check(boolean result) {
        if (!result) throw new AssertionError("case " + (count+1));
        count++;
    }
    public static void main(String[] args) {
        String chat = "/v1/chat/completions";
        String root = "https://proxy.example/api";
        for (String suffix : new String[]{"", "/", "/v1", "/v1/", chat, chat + "/"}) {
            check(ApiEndpoint.resolve(root + suffix, chat, true).equals(root + chat));
        }
        check(ApiEndpoint.resolve(ApiEndpoint.GO, chat, true).equals("https://opencode.ai/inference/go/openai/v1/chat/completions"));
        check(ApiEndpoint.resolve(root + "/v1?x=1", "/v1/messages", true).equals(root + "/v1/messages?x=1"));
        check(ApiEndpoint.resolve(root + "/", chat, false).equals(root + "/"));
        check(!ApiEndpoint.deepSeek("https://api.deepseek.com.example.org"));
        check(ApiEndpoint.deepSeek("https://API.DEEPSEEK.COM/v1"));
        check(!ApiEndpoint.deepSeek(ApiEndpoint.GO));
        check(ApiEndpoint.openCode(ApiEndpoint.GO));
        check(!ApiEndpoint.openCode("https://opencode.ai@evil.example"));
        System.out.println(count + " checks passed");
    }
}
