package com.oldphonecam.sender;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.io.InputStreamReader;

/**
 * Root 能力封装。
 *
 * 所有 shell 调用都走 `su -c`，失败一律降级为"无 root"，绝不抛异常出去把服务拖死。
 */
public final class RootHelper {

    private static final String TAG = "RootHelper";

    private RootHelper() {}

    /** 执行一条命令，返回 {"exitCode", "stdout", "stderr"}。ok 时 exit=0。 */
    public static Result exec(String cmd) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            String out = readAll(p.getInputStream());
            String err = readAll(p.getErrorStream());

            // 老 su 没有超时控制，最多等 8 秒，避免卡死
            boolean done;
            try {
                done = p.waitFor(8, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                done = false;
            }
            if (!done) {
                try { p.destroy(); } catch (Throwable ignored) {}
                return new Result(false, -1, out, err + " [超时]");
            }
            return new Result(p.exitValue() == 0, p.exitValue(), out, err);
        } catch (Throwable e) {
            return new Result(false, -1, "", String.valueOf(e));
        } finally {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) {}
        }
    }

    private static String readAll(java.io.InputStream in) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        } catch (Throwable ignored) {}
        return sb.toString().trim();
    }

    public static final class Result {
        public final boolean ok;
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        Result(boolean ok, int exitCode, String stdout, String stderr) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        @Override public String toString() {
            return "ok=" + ok + " exit=" + exitCode
                    + " out=" + stdout + (stderr.isEmpty() ? "" : " err=" + stderr);
        }
    }

    /** 供 UI 展示的一句话 root 状态。 */
    public static String describeRoot() {
        Result id = exec("id");
        if (!id.ok) return "无 Root（su 不可用）";
        StringBuilder sb = new StringBuilder();
        sb.append("Root 可用\n").append(id.stdout);
        Result magisk = exec("magisk -V");
        if (magisk.ok) sb.append("\nMagisk 版本: ").append(magisk.stdout);
        return sb.toString();
    }

    /**
     * 开机自启 + 保活加固。
     *  - 加入 Magisk 自启（写 init.d 脚本，设备重启后拉起服务）
     *  - 关闭该 App 的电池优化（doze 白名单）
     *  - 华为 EMUI 受保护应用：通过 hw 私有节点尽量放开
     */
    public static String installAutostart(Context ctx, String pkg) {
        StringBuilder log = new StringBuilder();

        // 1) doze 白名单
        Result r = exec("dumpsys deviceidle whitelist +" + pkg);
        log.append("[doze 白名单] ").append(r.ok ? "已加入" : "失败: " + r.stderr).append('\n');

        // 2) 华为省电策略：把应用加入受保护列表（不同 EMUI 版本路径不同，逐个尝试）
        String[] hwNodes = {
                "settings put system app_protect_list " + pkg,
        };
        for (String cmd : hwNodes) {
            Result hr = exec(cmd);
            log.append("[EMUI 受保护] ").append(hr.ok ? "ok" : "跳过").append('\n');
        }

        // 3) init.d 自启脚本（依赖 Magisk 的 init.d 支持；不存在则跳过）
        String script = "#!/system/bin/sh\n"
                + "sleep 30\n"
                + "am startservice -n " + pkg + "/.MonitorService "
                + "-a com.oldphonecam.sender.START\n";
        String[] initdPaths = {
                "/data/adb/service.d/oldphonecam.sh",
                "/data/adb/init.d/oldphonecam.sh",
        };
        boolean wrote = false;
        for (String path : initdPaths) {
            Result chk = exec("ls -d " + new File(path).getParent());
            if (!chk.ok) continue;
            // 用 base64 避免引号/换行转义问题
            String b64 = android.util.Base64.encodeToString(
                    script.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    android.util.Base64.NO_WRAP);
            Result w = exec("echo " + b64 + " | base64 -d > " + path
                    + " && chmod 755 " + path);
            log.append("[开机自启] ").append(path).append(w.ok ? " 已写入" : " 失败:" + w.stderr)
               .append('\n');
            if (w.ok) { wrote = true; break; }
        }
        if (!wrote) {
            log.append("[开机自启] 未找到 service.d/init.d 目录，改由 BOOT_COMPLETED 广播拉起\n");
        }
        Log.i(TAG, "installAutostart: " + log);
        return log.toString();
    }

    /** 性能与省电相关的一次性优化：CPU 调度、屏幕常亮、防休眠。 */
    public static String optimizePower(Context ctx) {
        StringBuilder log = new StringBuilder();
        String[][] cmds = {
                {"屏幕常亮", "svc power stayon true"},
                {"保持唤醒", "settings put global stay_on_while_plugged_in 3"},
        };
        for (String[] c : cmds) {
            Result r = exec(c[1]);
            log.append('[').append(c[0]).append("] ")
               .append(r.ok ? "已设置" : "失败:" + r.stderr).append('\n');
        }
        return log.toString();
    }
}
