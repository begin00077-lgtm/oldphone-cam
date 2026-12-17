package com.oldphonecam.viewer;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.widget.Toast;

/**
 * 录像下载器。
 *
 * 用系统 DownloadManager 下载，文件保存到公开目录：
 *   /sdcard/Movies/OldPhoneCam/<文件名>.mp4
 *
 * 用户可以用文件管理器 / 相册直接查看、播放、分享、删除。
 * 下载在后台进行，退出 App 也会继续。
 */
public class DownloaderActivity extends Activity {

    /** 触发下载后立即退出，不需要界面 */
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        String url = getIntent().getStringExtra("url");
        String name = getIntent().getStringExtra("name");
        if (url != null && name != null) {
            enqueue(this, url, name);
        }
        finish();
    }

    public static void enqueue(Context ctx, String url, String fileName) {
        try {
            if (!fileName.endsWith(".mp4")) fileName = fileName + ".mp4";

            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setTitle(fileName);
            req.setDescription("监控录像");
            req.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            // 公开目录：/sdcard/Movies/OldPhoneCam/
            req.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_MOVIES + "/OldPhoneCam", fileName);
            req.setAllowedOverMetered(true);
            req.setAllowedOverRoaming(false);

            DownloadManager dm =
                    (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(req);
                Toast.makeText(ctx,
                        "开始下载，完成后可在相册 → Movies/OldPhoneCam 找到",
                        Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Toast.makeText(ctx, "下载失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
}
