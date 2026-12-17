package com.oldphonecam.sender.account;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 端到端账号系统。
 *
 * 安全设计：
 *   - 密码用 PBKDF2-HMAC-SHA256（10 万次迭代）加盐哈希存储，不存明文
 *   - 登录成功后发放会话令牌（32 字节随机），有效期 30 天
 *   - 令牌校验用常量时间比较，防时序攻击
 *   - 同一账号连续 5 次密码错误，锁定 10 分钟
 *   - 最多 10 个账号
 *
 * 存储：/data/data/<pkg>/files/accounts.dat（应用私有目录）
 */
public class AccountManager {

    private static final String TAG = "Accounts";
    /** 单账号模式：只保留一个共享账号 */
    private static final int MAX_ACCOUNTS = 1;
    /** 同一账号允许的最大并发会话数（10 人同时看） */
    private static final int MAX_SESSIONS = 10;
    private static final int PBKDF2_ITERATIONS = 100_000;
    private static final long SESSION_VALID_MS = 30L * 24 * 60 * 60 * 1000;   // 30 天
    private static final int MAX_FAIL = 5;
    private static final long LOCK_MS = 10 * 60 * 1000;    // 10 分钟

    private final File storeFile;
    private final Map<String, Account> accounts = new HashMap<>();
    private final SecureRandom random = new SecureRandom();

    public static class Account {
        public String username;
        public byte[] salt;
        public byte[] hash;
        public boolean admin;           // 是否管理员（可管理其他账号）
        public long createdAt;
        public long lastLoginAt;
        public int failCount;
        public long lockUntil;
        /** 并发会话：允许多人用同一账号同时观看 */
        public final List<Session> sessions = new ArrayList<>();
        public boolean canViewLive = true;
        public boolean canViewRecord = true;
    }

    /** 一个登录会话 */
    public static class Session {
        public String token;
        public long expireAt;
        public String device;      // 设备标识，便于查看谁在看
        public long createdAt;
    }

    public AccountManager(Context ctx) {
        File dir = ctx.getFilesDir();
        if (!dir.exists()) dir.mkdirs();
        storeFile = new File(dir, "accounts.dat");
        load();

        // 单账号模式：首次启动自动创建共享账号 admin / 123456
        if (accounts.isEmpty()) {
            String err = addAccount("admin", "123456", true, true, true);
            if (err == null) {
                Log.i(TAG, "已创建默认共享账号 admin / 123456，请尽快改密码");
            } else {
                Log.w(TAG, "创建默认账号失败: " + err);
            }
        }
    }

    /** 修改密码（单账号模式下最常用）。 */
    public synchronized String changePassword(String username, String newPassword) {
        Account a = accounts.get(username);
        if (a == null) return "账号不存在";
        if (newPassword == null || newPassword.length() < 4) return "密码至少 4 位";
        a.salt = new byte[16];
        random.nextBytes(a.salt);
        a.hash = hash(newPassword, a.salt);
        a.sessions.clear();   // 改密后所有设备重新登录
        save();
        Log.i(TAG, "账号 " + username + " 密码已修改，所有会话已注销");
        return null;
    }

    // ---------------------------------------------------------------- 账号管理

    public synchronized String addAccount(String username, String password,
                                          boolean admin, boolean canLive, boolean canRecord) {
        if (username == null || username.trim().isEmpty()) return "用户名不能为空";
        if (password == null || password.length() < 4) return "密码至少 4 位";
        if (accounts.size() >= MAX_ACCOUNTS) {
            return "最多 " + MAX_ACCOUNTS + " 个账号，请先删除";
        }
        if (accounts.containsKey(username)) return "用户名已存在";

        Account a = new Account();
        a.username = username;
        a.admin = admin;
        a.canViewLive = canLive;
        a.canViewRecord = canRecord;
        a.createdAt = System.currentTimeMillis();
        a.salt = new byte[16];
        random.nextBytes(a.salt);
        a.hash = hash(password, a.salt);
        accounts.put(username, a);
        save();
        Log.i(TAG, "添加账号 " + username + (admin ? "（管理员）" : ""));
        return null;   // null = 成功
    }

    public synchronized boolean removeAccount(String username) {
        if (!accounts.containsKey(username)) return false;
        if (accounts.get(username).admin && adminCount() <= 1) {
            return false;   // 不能删最后一个管理员
        }
        accounts.remove(username);
        save();
        Log.i(TAG, "删除账号 " + username);
        return true;
    }

    public synchronized Account get(String username) {
        return accounts.get(username);
    }

    public synchronized List<Account> list() {
        List<Account> out = new ArrayList<>(accounts.values());
        out.sort((a, b) -> a.username.compareTo(b.username));
        return out;
    }

    private int adminCount() {
        int n = 0;
        for (Account a : accounts.values()) if (a.admin) n++;
        return n;
    }

    // ---------------------------------------------------------------- 登录

    /**
     * 登录，成功返回会话令牌。
     * @return 令牌字符串；失败返回 null，错误原因见 getLastError()
     */
    private String lastError;

    public synchronized String login(String username, String password) {
        lastError = null;
        Account a = accounts.get(username);
        if (a == null) {
            lastError = "用户名或密码错误";
            return null;
        }
        long now = System.currentTimeMillis();
        if (a.lockUntil > now) {
            long min = (a.lockUntil - now) / 60000 + 1;
            lastError = "密码错误次数过多，请 " + min + " 分钟后再试";
            return null;
        }
        byte[] calc = hash(password, a.salt);
        if (!constantTimeEquals(calc, a.hash)) {
            a.failCount++;
            if (a.failCount >= MAX_FAIL) {
                a.lockUntil = now + LOCK_MS;
                a.failCount = 0;
                Log.w(TAG, "账号 " + username + " 已锁定 10 分钟");
            }
            save();
            lastError = "用户名或密码错误";
            return null;
        }
        // 成功
        a.failCount = 0;
        a.lockUntil = 0;
        a.lastLoginAt = now;

        // 清理过期会话
        a.sessions.removeIf(s -> s.expireAt <= now);
        // 超过上限时踢掉最早的那一个
        while (a.sessions.size() >= MAX_SESSIONS) {
            Session oldest = null;
            for (Session s : a.sessions) {
                if (oldest == null || s.createdAt < oldest.createdAt) oldest = s;
            }
            if (oldest == null) break;
            a.sessions.remove(oldest);
            Log.i(TAG, "会话数已达上限，踢出最早会话");
        }

        byte[] tok = new byte[32];
        random.nextBytes(tok);
        Session s = new Session();
        s.token = hex(tok);
        s.createdAt = now;
        s.expireAt = now + SESSION_VALID_MS;
        s.device = "";
        a.sessions.add(s);
        save();
        Log.i(TAG, "账号 " + username + " 登录成功，当前在线会话 " + a.sessions.size());
        return s.token;
    }

    public String getLastError() { return lastError; }

    /** 校验会话令牌是否有效，返回对应账号。 */
    public synchronized Account validateToken(String token) {
        if (token == null || token.isEmpty()) return null;
        long now = System.currentTimeMillis();
        byte[] tb = token.getBytes(StandardCharsets.UTF_8);
        for (Account a : accounts.values()) {
            for (Session s : a.sessions) {
                if (s.expireAt > now
                        && constantTimeEquals(
                                s.token.getBytes(StandardCharsets.UTF_8), tb)) {
                    return a;
                }
            }
        }
        return null;
    }

    /** 使某账号的会话失效（踢下线）。 */
    public synchronized void revokeSession(String username) {
        Account a = accounts.get(username);
        if (a != null) {
            a.sessions.clear();
            save();
            Log.i(TAG, "已注销 " + username + " 的会话");
        }
    }

    /** 注销所有会话。 */
    public synchronized void revokeAll() {
        for (Account a : accounts.values()) {
            a.sessions.clear();
        }
        save();
    }

    /** 当前所有在线会话数。 */
    public synchronized int onlineCount() {
        long now = System.currentTimeMillis();
        int n = 0;
        for (Account a : accounts.values()) {
            for (Session s : a.sessions) if (s.expireAt > now) n++;
        }
        return n;
    }

    // ---------------------------------------------------------------- 加密

    private static byte[] hash(String password, byte[] salt) {
        // Android 7 只有 PBKDF2WithHmacSHA1，SHA256 变体是 API 26 才有的。
        // 优先用 SHA256，不可用时回退到 SHA1（迭代次数相同，安全性仍可接受）。
        try {
            return pbkdf2("PBKDF2WithHmacSHA256", password, salt);
        } catch (Throwable t) {
            try {
                return pbkdf2("PBKDF2WithHmacSHA1", password, salt);
            } catch (Throwable t2) {
                Log.e(TAG, "哈希失败", t2);
                return new byte[32];
            }
        }
    }

    private static byte[] pbkdf2(String algo, String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt,
                    PBKDF2_ITERATIONS, 256);
            SecretKeyFactory f = SecretKeyFactory.getInstance(algo);
            return f.generateSecret(spec).getEncoded();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        int r = 0;
        for (int i = 0; i < a.length; i++) r |= a[i] ^ b[i];
        return r == 0;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ---------------------------------------------------------------- 持久化

    private void save() {
        try {
            StringBuilder sb = new StringBuilder();
            for (Account a : accounts.values()) {
                sb.append("U|").append(esc(a.username))
                  .append('|').append(hex(a.salt))
                  .append('|').append(hex(a.hash))
                  .append('|').append(a.admin ? 1 : 0)
                  .append('|').append(a.canViewLive ? 1 : 0)
                  .append('|').append(a.canViewRecord ? 1 : 0)
                  .append('|').append(a.createdAt)
                  .append('|').append(a.lastLoginAt)
                  .append('\n');
                // 会话单独一行：S|用户名|token|创建时间|过期时间
                for (Session s : a.sessions) {
                    sb.append("S|").append(esc(a.username))
                      .append('|').append(s.token)
                      .append('|').append(s.createdAt)
                      .append('|').append(s.expireAt)
                      .append('\n');
                }
            }
            FileOutputStream fo = new FileOutputStream(storeFile);
            fo.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            fo.close();
            // 权限收紧（尽量）
            storeFile.setReadable(false, false);
            storeFile.setReadable(true, true);
            storeFile.setWritable(false, false);
            storeFile.setWritable(true, true);
        } catch (Throwable t) {
            Log.e(TAG, "保存失败", t);
        }
    }

    private void load() {
        try {
            if (!storeFile.exists()) {
                Log.i(TAG, "首次启动，账号库为空");
                return;
            }
            FileInputStream fi = new FileInputStream(storeFile);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fi.read(buf)) > 0) bo.write(buf, 0, n);
            fi.close();
            String text = bo.toString("UTF-8");
            for (String line : text.split("\n")) {
                if (line.startsWith("U|")) {
                    String[] f = line.split("\\|", -1);
                    if (f.length < 9) continue;
                    Account a = new Account();
                    a.username = unesc(f[1]);
                    a.salt = fromHex(f[2]);
                    a.hash = fromHex(f[3]);
                    a.admin = "1".equals(f[4]);
                    a.canViewLive = "1".equals(f[5]);
                    a.canViewRecord = "1".equals(f[6]);
                    a.createdAt = parseLong(f[7]);
                    a.lastLoginAt = parseLong(f[8]);
                    accounts.put(a.username, a);
                } else if (line.startsWith("S|")) {
                    String[] f = line.split("\\|", -1);
                    if (f.length < 5) continue;
                    Account a = accounts.get(unesc(f[1]));
                    if (a == null) continue;
                    Session s = new Session();
                    s.token = f[2];
                    s.createdAt = parseLong(f[3]);
                    s.expireAt = parseLong(f[4]);
                    if (System.currentTimeMillis() < s.expireAt) a.sessions.add(s);
                }
            }
            Log.i(TAG, "已加载 " + accounts.size() + " 个账号，"
                    + onlineCount() + " 个有效会话");
        } catch (Throwable t) {
            Log.e(TAG, "加载失败", t);
        }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Throwable t) { return 0; }
    }

    private static byte[] fromHex(String s) {
        if (s == null || s.length() % 2 != 0) return new byte[0];
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String esc(String s) {
        return s.replace("|", "\u0001").replace("\n", "\u0002");
    }

    private static String unesc(String s) {
        return s.replace("\u0001", "|").replace("\u0002", "\n");
    }
}
