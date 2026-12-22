"""生成「一帧」验证用测试视频（不同分辨率/容器/编码/旋转/VFR/HDR/8K）。

依赖：Python 3 与 imageio-ffmpeg（pip install imageio-ffmpeg），以及系统中可用的字体文件。
用法：python tools/gen_test_videos.py
输出：工程根目录下的 samples/ 目录（该目录不作为源码提交）
环境变量：YIZHEN_FONT_DIR 指定字体目录，YIZHEN_FONT 指定字体文件名（默认 arialbd.ttf）。
"""
import os
import subprocess
import sys

import imageio_ffmpeg

FFMPEG = imageio_ffmpeg.get_ffmpeg_exe()
OUT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "samples"))
FONT_DIR = os.environ.get("YIZHEN_FONT_DIR", r"C:\Windows\Fonts")
FONT = os.environ.get("YIZHEN_FONT", "arialbd.ttf")
os.makedirs(OUT, exist_ok=True)


def run(args, cwd=FONT_DIR):
    cmd = [FFMPEG, "-hide_banner", "-loglevel", "error", "-y"] + args
    print(">", " ".join(cmd[5:])[:200])
    r = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True)
    if r.returncode != 0:
        print(r.stderr[-1500:])
        raise SystemExit(f"ffmpeg failed ({r.returncode})")


def drawtext(size_expr="h-th-40", fontsize=140):
    return (
        f"drawtext=fontfile={FONT}:text='F%{{n}}':fontsize={fontsize}:fontcolor=white:"
        f"box=1:boxcolor=black@0.65:boxborderw=12:x=(w-tw)/2:y={size_expr}"
    )


def main():
    # 1) 1080p H.264 30fps 4s（帧号烧录，验证帧精确）
    run(["-f", "lavfi", "-i", f"testsrc2=size=1920x1080:rate=30:duration=4",
         "-vf", drawtext(), "-c:v", "libx264", "-preset", "veryfast", "-crf", "24",
         "-pix_fmt", "yuv420p", "-movflags", "+faststart", os.path.join(OUT, "1080p_h264_30.mp4")])

    # 2) 720p：低于 1080，1080 档应保持原尺寸 1280x720
    run(["-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30:duration=3",
         "-vf", drawtext(fontsize=90), "-c:v", "libx264", "-preset", "veryfast", "-crf", "24",
         "-pix_fmt", "yuv420p", os.path.join(OUT, "720p_h264_30.mp4")])

    # 3) 4K 3840x2160 30fps 2s H.264
    run(["-f", "lavfi", "-i", "testsrc2=size=3840x2160:rate=30:duration=2",
         "-vf", drawtext(fontsize=240), "-c:v", "libx264", "-preset", "ultrafast", "-crf", "30",
         "-pix_fmt", "yuv420p", "-movflags", "+faststart", os.path.join(OUT, "2160p_h264_30.mp4")])

    # 4) 竖屏 1080x1920 30fps 2s H.264
    run(["-f", "lavfi", "-i", "testsrc2=size=1080x1920:rate=30:duration=2",
         "-vf", drawtext(fontsize=120), "-c:v", "libx264", "-preset", "veryfast", "-crf", "26",
         "-pix_fmt", "yuv420p", os.path.join(OUT, "portrait_1080x1920_h264_30.mp4")])

    # 5) 旋转元数据：编码 1920x1080 + rotate=90 -> 显示 1080x1920
    run(["-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=30:duration=2",
         "-vf", drawtext(), "-c:v", "libx264", "-preset", "veryfast", "-crf", "26",
         "-pix_fmt", "yuv420p", "-metadata:s:v:0", "rotate=90",
         os.path.join(OUT, "rot90_1920x1080_h264.mp4")])

    # 6) VFR：前 30 帧 50fps，随后 30 帧 20fps
    run(["-f", "lavfi", "-i", "testsrc2=size=640x360:rate=60:duration=4",
         "-vf", "select='not(mod(n,2))',setpts='if(lt(N,30),N*0.02,0.6+(N-30)*0.05)/TB',"
                + drawtext(fontsize=52),
         "-fps_mode", "vfr", "-c:v", "libx264", "-preset", "veryfast", "-crf", "24",
         "-pix_fmt", "yuv420p", os.path.join(OUT, "vfr_360p_h264.mp4")])

    # 7) WebM VP9 640x360 25fps 2s
    run(["-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25:duration=2",
         "-vf", drawtext(fontsize=52), "-c:v", "libvpx-vp9", "-b:v", "600k", "-deadline", "realtime",
         "-cpu-used", "8", "-pix_fmt", "yuv420p", os.path.join(OUT, "vga_vp9.webm")])

    # 8) MKV + HEVC 1280x720 25fps 2s
    run(["-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=25:duration=2",
         "-vf", drawtext(fontsize=90), "-c:v", "libx265", "-preset", "ultrafast", "-crf", "28",
         "-x265-params", "log-level=error", "-pix_fmt", "yuv420p", os.path.join(OUT, "mkv_h265.mkv")])

    # 9) TS 容器（MPEG-TS，H.264 720p）
    run(["-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=25:duration=2",
         "-vf", drawtext(fontsize=90), "-c:v", "libx264", "-preset", "veryfast", "-crf", "26",
         "-pix_fmt", "yuv420p", "-f", "mpegts", os.path.join(OUT, "ts_h264.ts")])

    # 10) 8K 7680x4320 HEVC 12 帧（不设上限的原生档验证素材）
    run(["-f", "lavfi", "-i", "testsrc2=size=7680x4320:rate=24:duration=0.5",
         "-vf", drawtext(fontsize=420), "-c:v", "libx265", "-preset", "ultrafast", "-crf", "32",
         "-x265-params", "log-level=error:pools=8", "-pix_fmt", "yuv420p",
         os.path.join(OUT, "8k_hevc_24.mp4")])

    # 11) HDR10（HEVC 10bit PQ BT.2020）1080p 30fps 1.5s
    run(["-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=30:duration=1.5",
         "-vf", drawtext(), "-c:v", "libx265", "-preset", "ultrafast", "-crf", "24",
         "-pix_fmt", "yuv420p10le",
         "-x265-params", "log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:range=limited",
         "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc",
         "-movflags", "+faststart", os.path.join(OUT, "hdr10_1080p_hevc10.mp4")])

    # 12) 纯红画面（校验 RGBA 通路通道顺序）640x360 30fps 1s
    run(["-f", "lavfi", "-i", "color=c=red:size=640x360:rate=30:duration=1",
         "-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-pix_fmt", "yuv420p",
         os.path.join(OUT, "red_640x360_h264.mp4")])

    # 13) 冷门编码 WMV2（检验不支持时的明确报错）
    run(["-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25:duration=1",
         "-c:v", "wmv2", "-b:v", "300k", os.path.join(OUT, "legacy_wmv2.wmv")])

    print("done ->", OUT)
    for f in sorted(os.listdir(OUT)):
        p = os.path.join(OUT, f)
        print(f"  {f:36s} {os.path.getsize(p)/1024/1024:8.2f} MB")


if __name__ == "__main__":
    main()