# -*- coding: utf-8 -*-
"""
[v114] 存量视频历史补首帧封面：
- 遍历 shot_video_history 中 video_status='done' 且 video_url 指向本地 /files/videos/ 的记录
- 用 ffmpeg 抽第 0 帧 -> uploads/videos/covers/{shotId}_{ts}.jpg
- 更新 cover_url（http://localhost:8080/files/videos/covers/...）
只读视频文件，仅更新 cover_url 字段；失败记录跳过不中断。
"""
import os
import subprocess
import time
import uuid
import pymysql

FFMPEG = r"D:\wordbuddy\yingju-java\ffmpeg\bin\ffmpeg.exe"
UPLOADS = r"D:\wordbuddy\yingju-java\uploads"
PUBLIC_BASE = "http://localhost:8080/files"
DB = dict(host="127.0.0.1", user="root", password="root", database="yingju", charset="utf8mb4")


def main():
    conn = pymysql.connect(**DB)
    cur = conn.cursor(pymysql.cursors.DictCursor)
    cur.execute(
        "SELECT id, shot_id, video_url, cover_url FROM shot_video_history "
        "WHERE video_status='done' AND video_url LIKE %s "
        "AND (cover_url IS NULL OR cover_url='') ORDER BY created_at",
        ("%/files/videos/%",),
    )
    rows = cur.fetchall()
    print(f"待补封面: {len(rows)} 条")
    ok = fail = 0
    for r in rows:
        hid, sid, vurl = r["id"], r["shot_id"], r["video_url"]
        # 解析相对路径 uploads/videos/xxx.mp4
        prefix = PUBLIC_BASE + "/"
        if not vurl.startswith(prefix):
            print(f"[skip] 非本存储 URL: {vurl[:80]}")
            fail += 1
            continue
        rel = vurl[len(prefix):]
        src = os.path.normpath(os.path.join(UPLOADS, rel))
        if not src.startswith(os.path.normpath(UPLOADS)) or not os.path.isfile(src):
            print(f"[skip] 文件不存在: {src}")
            fail += 1
            continue
        ts = int(time.time() * 1000)
        jpg_rel = f"videos/covers/{sid}_{ts}.jpg"
        jpg = os.path.normpath(os.path.join(UPLOADS, jpg_rel))
        os.makedirs(os.path.dirname(jpg), exist_ok=True)
        try:
            p = subprocess.run(
                [FFMPEG, "-y", "-i", src, "-vframes", "1", "-q:v", "3", jpg],
                capture_output=True, timeout=60,
            )
            if p.returncode != 0 or not os.path.isfile(jpg) or os.path.getsize(jpg) == 0:
                print(f"[fail] ffmpeg 抽帧失败: {src}")
                fail += 1
                continue
            cover_url = f"{PUBLIC_BASE}/{jpg_rel}"
            cur.execute("UPDATE shot_video_history SET cover_url=%s WHERE id=%s", (cover_url, hid))
            conn.commit()
            print(f"[ok] {hid[:8]} cover={cover_url}")
            ok += 1
        except Exception as e:
            print(f"[fail] {hid[:8]} err={e}")
            fail += 1
    cur.close()
    conn.close()
    print(f"完成: ok={ok} fail={fail}")


if __name__ == "__main__":
    main()
