package com.oldphonecam.sender.rtc;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 极简 HTTP 信令服务（无第三方依赖，替代 VPS 上的信令服务器）。
 *
 * 设计要点：
 *  - 手机端自己当信令服务器，监听 8080，观看端直接 HTTP 请求。
 *  - 局域网：http://<手机IP>:8080
 *  - 公网无 IP：配合 Tailscale，http://<tailscale-IP>:8080
 *  - 只暴露 3 个接口，全部要求携带配对令牌，杜绝裸奔。
 *
 * 接口：
 *   GET  /offer?token=XXX        取 offer（SDP + ICE），首次会等待生成
 *   POST /answer?token=XXX       提交 answer
 *   POST /ice?token=XXX          提交观看端 candidate
 *   GET  /ice?token=XXX          取本端 candidate（增量）
 *   GET  /health                 无鉴权，仅返回 ok，用于探活
 *
 * 注意：这是第一版「跑通链路」的信令。正式版会换成 WebSocket + 加密，
 * 并加入一次性配对码、证书绑定。
 */
public class SignalingServer {

    private static final String TAG = "Signaling";
    public static final int PORT = 8080;

    public interface Handler {
        /** 返回要发给客户端的 JSON 文本。 */
        String onGetOffer();
        String onAnswer(String body);
        String onLocalIce();
        String onRemoteIce(String body);
        /** 返回内嵌的观看页 HTML（同一源，避免 CORS 与混合内容问题）。 */
        String onViewerHtml();
        /** 观看端请求立即关键帧（丢包恢复）。 */
        default String onKeyFrameRequest() { return "{\"ok\":false}"; }
        /** 观看端报告网络拥塞。 */
        default String onCongestion(int lost) { return "{\"ok\":false}"; }
        /** 观看端报告网络良好。 */
        default String onNetworkOk() { return "{\"ok\":false}"; }
        /** 观看端切换画质：宽、高、目标码率。 */
        default String onQualityChange(int w, int h, int bitrate) { return "{\"ok\":false}"; }
        /** 观看端调整曝光补偿（逆光提亮）。 */
        default String onExposure(int ev) { return "{\"ok\":false}"; }
        /** 账号登录。 */
        default String onLogin(String body) { return "{\"ok\":false}"; }
        /** 录像列表。 */
        default String onRecordList(String token) { return "{\"ok\":false}"; }
        /** 录像文件下载。 */
        default java.io.File onRecordFile(String token, String name) { return null; }
        /** 录像设置：分段时长、开关。 */
        default String onRecordSettings(String token, String body) { return "{\"ok\":false}"; }
        /** 修改账号密码。 */
        default String onChangePassword(String body) { return "{\"ok\":false}"; }
        /** 登录后凭会话令牌换取视频流配对令牌。 */
        default String onPair(String session) { return "{\"ok\":false}"; }
        /** 删除单个录像文件。 */
        default String onRecordDelete(String session, String name) { return "{\"ok\":false}"; }
        /** 设置固定码率模式。 */
        default String onBitrateMode(String session, boolean fixed) { return "{\"ok\":false}"; }
    }

    private final Handler handler;
    private final String token;
    private ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running;

    public SignalingServer(Handler handler, String token) {
        this.handler = handler;
        this.token = token;
    }

    public void start() {
        running = true;
        new Thread(() -> {
            try {
                server = new ServerSocket(PORT);
                Log.i(TAG, "信令服务启动，端口 " + PORT);
                while (running) {
                    Socket s = server.accept();
                    pool.execute(() -> handle(s));
                }
            } catch (Throwable t) {
                if (running) Log.e(TAG, "信令服务异常", t);
            }
        }, "signaling").start();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
        pool.shutdownNow();
        Log.i(TAG, "信令服务已停止");
    }

    // ---------------------------------------------------------------- HTTP

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(10_000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            String head = readHead(in);
            if (head == null || head.isEmpty()) return;

            String[] first = head.split("\r\n")[0].split(" ");
            if (first.length < 2) return;
            String method = first[0];
            String path = first[1];

            int contentLen = 0;
            String rangeHeader = null;
            for (String line : head.split("\r\n")) {
                String lower = line.toLowerCase();
                if (lower.startsWith("content-length:")) {
                    contentLen = Integer.parseInt(line.substring(15).trim());
                } else if (lower.startsWith("range:")) {
                    rangeHeader = line.substring(6).trim();
                }
            }
            String body = "";
            if (contentLen > 0) {
                byte[] buf = new byte[contentLen];
                int read = 0;
                while (read < contentLen) {
                    int n = in.read(buf, read, contentLen - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            writeResponse(out, route(method, path, body), rangeHeader);
        } catch (Throwable t) {
            Log.w(TAG, "处理请求失败", t);
        }
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int prev = -1, cur;
        while ((cur = in.read()) >= 0) {
            bo.write(cur);
            if (prev == '\r' && cur == '\n' && bo.size() >= 4) {
                byte[] b = bo.toByteArray();
                int n = b.length;
                if (b[n - 4] == '\r' && b[n - 3] == '\n') break;
            }
            prev = cur;
        }
        return bo.toString("UTF-8");
    }

    private String route(String method, String uri, String body) {
        String path = uri;
        String query = "";
        int q = uri.indexOf('?');
        if (q >= 0) {
            path = uri.substring(0, q);
            query = uri.substring(q + 1);
        }

        // CORS 预检请求：浏览器跨域 POST 前会先发 OPTIONS，必须放行
        if ("OPTIONS".equals(method)) {
            return "{\"ok\":true}";
        }

        if (path.equals("/health")) {
            // 附带服务器时间，供观看端叠加显示时间戳（不写进视频）
            return "{\"ok\":true,\"time\":" + System.currentTimeMillis() + "}";
        }

        // 轻量时间信标：观看端每秒拉一次，用于画面左上角显示时间
        if (path.equals("/now")) {
            return "{\"t\":" + System.currentTimeMillis() + "}";
        }

        // 观看页：同一源分发，浏览器不会因为跨域/混合内容拒绝
        if (path.equals("/") || path.equals("/viewer") || path.equals("/viewer.html")) {
            return "__HTML__" + handler.onViewerHtml();
        }

        // 账号登录：不需要预置令牌，靠用户名密码换取会话令牌
        if (path.equals("/login") && "POST".equals(method)) {
            return handler.onLogin(body);
        }

        // 改密码：需要验证旧密码，不需要预置令牌
        if (path.equals("/passwd") && "POST".equals(method)) {
            return handler.onChangePassword(body);
        }

        // 用会话令牌换取配对令牌（观看端登录后调用）
        if (path.equals("/pair")) {
            return handler.onPair(param(query, "session"));
        }
        // 码率设置只校验 session，不要求配对令牌（与 /pair 同级）
        if (path.equals("/bitrate")) {
            return handler.onBitrateMode(param(query, "session"),
                    "1".equals(param(query, "fixed")));
        }

        String givenToken = param(query, "token");
        if (!token.equals(givenToken)) {
            Log.w(TAG, "令牌不匹配，拒绝 " + path);
            return "{\"error\":\"forbidden\"}";
        }

        switch (path) {
            case "/offer":
                if ("GET".equals(method)) return handler.onGetOffer();
                break;
            case "/answer":
                if ("POST".equals(method)) return handler.onAnswer(body);
                break;
            case "/ice":
                if ("POST".equals(method)) return handler.onRemoteIce(body);
                if ("GET".equals(method)) return handler.onLocalIce();
                break;
            case "/keyframe":
                return handler.onKeyFrameRequest();
            case "/congest":
                return handler.onCongestion(intField("{\"lost\":" + param(query, "lost") + "}", "lost", 0));
            case "/networkok":
                return handler.onNetworkOk();
            case "/quality": {
                int w = intField("{\"w\":" + param(query, "w") + "}", "w", 0);
                int h = intField("{\"h\":" + param(query, "h") + "}", "h", 0);
                int br = intField("{\"br\":" + param(query, "br") + "}", "br", 0);
                return handler.onQualityChange(w, h, br);
            }
            case "/exposure": {
                int ev = intField("{\"ev\":" + param(query, "ev") + "}", "ev", 0);
                return handler.onExposure(ev);
            }
            case "/records":
                return handler.onRecordList(param(query, "session"));
            case "/record/settings":
                return handler.onRecordSettings(param(query, "session"), body);
            case "/record/file": {
                java.io.File f = handler.onRecordFile(param(query, "session"),
                        param(query, "name"));
                if (f != null && f.exists()) {
                    return "__FILE__" + f.getAbsolutePath();
                }
                return "{\"error\":\"not found\"}";
            }
            case "/record/delete":
                return handler.onRecordDelete(param(query, "session"), param(query, "name"));
            default:
                break;
        }
        return "{\"error\":\"not found\"}";
    }

    private static String param(String query, String key) {
        for (String kv : query.split("&")) {
            int e = kv.indexOf('=');
            if (e > 0 && kv.substring(0, e).equals(key)) {
                return urlDecode(kv.substring(e + 1));
            }
        }
        return "";
    }

    /** URL 解码：客户端用 Uri.encode 编码过的参数必须还原 */
    private static String urlDecode(String s) {
        if (s == null || s.indexOf('%') < 0 && s.indexOf('+') < 0) return s;
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static void writeResponse(OutputStream out, String body) throws Exception {
        writeResponse(out, body, null);
    }

    /**
     * 输出响应。文件响应支持 HTTP Range（206 Partial Content），
     * 这是 MediaPlayer 在线播放 MP4 的必要条件 —— 它需要跳读文件末尾的 moov。
     */
    private static void writeResponse(OutputStream out, String body, String rangeHeader)
            throws Exception {
        // 录像文件
        if (body != null && body.startsWith("__FILE__")) {
            java.io.File f = new java.io.File(body.substring(8));
            if (!f.exists()) {
                body = "{\"error\":\"not found\"}";
            } else {
                serveFile(out, f, rangeHeader);
                return;
            }
        }

        boolean isHtml = body != null && body.startsWith("__HTML__");
        if (isHtml) body = body.substring(8);
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String ctype = isHtml
                ? "text/html; charset=utf-8"
                : "application/json; charset=utf-8";
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + ctype + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Access-Control-Max-Age: 86400\r\n"
                + "Cache-Control: no-store\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    /**
     * 输出视频文件，支持 HTTP Range。
     *
     * MediaPlayer 在线播放 MP4 时必须能随机访问 —— 它先读文件头，
     * 再跳到末尾找 moov 索引。只返回 200 全量会让它卡死超时。
     */
    private static void serveFile(OutputStream out, java.io.File f, String rangeHeader)
            throws Exception {
        long size = f.length();
        long start = 0;
        long end = size - 1;
        boolean partial = false;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            try {
                String spec = rangeHeader.substring(6).trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String s1 = spec.substring(0, dash).trim();
                    String s2 = spec.substring(dash + 1).trim();
                    if (!s1.isEmpty()) {
                        start = Long.parseLong(s1);
                        if (!s2.isEmpty()) end = Long.parseLong(s2);
                    } else if (!s2.isEmpty()) {
                        // bytes=-N 表示最后 N 字节
                        long n = Long.parseLong(s2);
                        start = Math.max(0, size - n);
                    }
                    if (start < 0) start = 0;
                    if (end >= size) end = size - 1;
                    if (start > end) {
                        // 范围非法
                        String h = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                                + "Content-Range: bytes */" + size + "\r\n"
                                + "Content-Length: 0\r\n"
                                + "Connection: close\r\n\r\n";
                        out.write(h.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return;
                    }
                    partial = true;
                }
            } catch (Throwable ignored) {
                start = 0;
                end = size - 1;
                partial = false;
            }
        }

        long length = end - start + 1;

        StringBuilder h = new StringBuilder();
        h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: video/mp4\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        h.append("Content-Length: ").append(length).append("\r\n");
        if (partial) {
            h.append("Content-Range: bytes ").append(start).append('-')
             .append(end).append('/').append(size).append("\r\n");
        }
        h.append("Content-Disposition: inline; filename=\"")
         .append(f.getName()).append("\"\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Cache-Control: no-store\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));

        java.io.RandomAccessFile raf = null;
        try {
            raf = new java.io.RandomAccessFile(f, "r");
            raf.seek(start);
            byte[] buf = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = raf.read(buf, 0, want);
                if (n < 0) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
        }
        Log.i(TAG, "发送录像 " + f.getName() + " [" + start + "-" + end + "/" + size
                + "]" + (partial ? " 分段" : " 全量"));
    }

    // ---------------------------------------------------------------- JSON 工具

    /** 极简 JSON 转义（不引第三方库）。 */
    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 从一个 JSON 串里取字符串字段（够用即可，不做完整 parser）。 */
    public static String field(String json, String name) {
        if (json == null) return null;
        String key = "\"" + name + "\"";
        int i = json.indexOf(key);
        if (i < 0) return null;
        int colon = json.indexOf(':', i + key.length());
        if (colon < 0) return null;
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        if (p >= json.length() || json.charAt(p) != '"') return null;
        p++;
        StringBuilder sb = new StringBuilder();
        while (p < json.length()) {
            char c = json.charAt(p);
            if (c == '\\' && p + 1 < json.length()) {
                char n = json.charAt(p + 1);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (p + 5 < json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(
                                        json.substring(p + 2, p + 6), 16));
                                p += 4;
                            } catch (Throwable ignored) {}
                        }
                        break;
                    default: sb.append(n);
                }
                p += 2;
                continue;
            }
            if (c == '"') break;
            sb.append(c);
            p++;
        }
        return sb.toString();
    }

    public static int intField(String json, String name, int def) {
        if (json == null) return def;
        String key = "\"" + name + "\"";
        int i = json.indexOf(key);
        if (i < 0) return def;
        int colon = json.indexOf(':', i + key.length());
        if (colon < 0) return def;
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        int start = p;
        while (p < json.length() && (Character.isDigit(json.charAt(p))
                || json.charAt(p) == '-')) p++;
        try {
            return Integer.parseInt(json.substring(start, p));
        } catch (Throwable t) {
            return def;
        }
    }
}
