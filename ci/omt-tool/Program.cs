// Herramienta de pruebas de OMT para la CI de Android Broadcast Pro.
// Usa la implementación OFICIAL de Open Media Transport (libomtnet + libvmx), no código de la app:
//   encode  <ancho> <alto> <fps> <archivo>    → fotograma VMX1 de barras de color (para probar el emisor Kotlin)
//   receive <dirección> <segundos> [x,y ...]  → recibe vídeo/audio/metadatos y mide colores en los puntos dados
//   discover <segundos>                       → lista las fuentes OMT anunciadas por DNS-SD
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using libomtnet;
using libomtnet.codecs;

static class Program
{
    // Barras al 75 %: gris, amarillo, cian, verde, magenta, rojo, azul (RGB).
    static readonly int[][] Bars = {
        new[]{191,191,191}, new[]{191,191,0}, new[]{0,191,191}, new[]{0,191,0},
        new[]{191,0,191}, new[]{191,0,0}, new[]{0,0,191} };

    static int Main(string[] a)
    {
        try
        {
            switch (a.Length > 0 ? a[0] : "")
            {
                case "encode": return Encode(int.Parse(a[1]), int.Parse(a[2]), int.Parse(a[3]), a[4]);
                case "receive": return Receive(a[1], double.Parse(a[2], System.Globalization.CultureInfo.InvariantCulture), a.Skip(3).ToArray());
                case "discover": return Discover(double.Parse(a[1], System.Globalization.CultureInfo.InvariantCulture));
            }
            Console.Error.WriteLine("Uso: encode|receive|discover …");
            return 2;
        }
        catch (Exception e) { Console.WriteLine("OMT_ERROR " + e); return 3; }
    }

    static void Rgb2Yuv(int r, int g, int b, out byte y, out byte u, out byte v)
    {
        // BT.709, rango limitado
        double Y = 16 + (0.1826 * r + 0.6142 * g + 0.0620 * b);
        double U = 128 + (-0.1006 * r - 0.3386 * g + 0.4392 * b);
        double V = 128 + (0.4392 * r - 0.3989 * g - 0.0403 * b);
        y = (byte)Math.Clamp(Math.Round(Y), 0, 255); u = (byte)Math.Clamp(Math.Round(U), 0, 255); v = (byte)Math.Clamp(Math.Round(V), 0, 255);
    }

    static int Encode(int w, int h, int fps, string path)
    {
        int stride = w * 2;
        byte[] uyvy = new byte[stride * h];
        for (int yy = 0; yy < h; yy++)
            for (int x = 0; x < w; x += 2)
            {
                int[] c = Bars[Math.Min(6, x * 7 / w)];
                Rgb2Yuv(c[0], c[1], c[2], out byte Y, out byte U, out byte V);
                int i = yy * stride + x * 2;
                uyvy[i] = U; uyvy[i + 1] = Y; uyvy[i + 2] = V; uyvy[i + 3] = Y;
            }
        var codec = new OMTVMX1Codec(w, h, fps, VMXProfile.OMT_SQ, VMXColorSpace.BT709);
        byte[] dst = new byte[10485760];
        var h1 = GCHandle.Alloc(uyvy, GCHandleType.Pinned);
        int len;
        try { len = codec.Encode(VMXImageType.UYVY, h1.AddrOfPinnedObject(), stride, dst, false); }
        finally { h1.Free(); }
        int prev = codec.GetEncodedPreviewLength();
        using (var f = new BinaryWriter(File.Create(path)))
        {
            f.Write(len); f.Write(prev); f.Write(dst, 0, len);
        }
        Console.WriteLine($"OMT_ENCODE {w}x{h} vmx={len} bytes preview={prev} bytes");
        return len > 0 ? 0 : 1;
    }

    static int Receive(string address, double seconds, string[] probes)
    {
        Console.WriteLine("OMT_RECEIVE conectando a " + address);
        using var r = new OMTReceive(address, OMTFrameType.Video | OMTFrameType.Audio | OMTFrameType.Metadata,
            OMTPreferredVideoFormat.UYVY, OMTReceiveFlags.None);
        r.SetTally(new OMTTally(0, 1)); // programa, como hace vMix con la fuente al aire
        var sw = Stopwatch.StartNew();
        int video = 0, audio = 0, meta = 0, w = 0, h = 0, sr = 0, ch = 0;
        double fps = 0, audioPeak = 0;
        long firstV = -1, lastV = -1, firstA = -1, lastA = -1, firstVms = -1;
        var colors = new Dictionary<string, string>();
        var metas = new List<string>();
        OMTMediaFrame f = new OMTMediaFrame();
        while (sw.Elapsed.TotalSeconds < seconds)
        {
            if (!r.Receive(OMTFrameType.Video | OMTFrameType.Audio | OMTFrameType.Metadata, 100, ref f)) continue;
            if (f.Type == OMTFrameType.Video)
            {
                video++; w = f.Width; h = f.Height; if (f.FrameRateD > 0) fps = (double)f.FrameRateN / f.FrameRateD;
                if (firstV < 0) { firstV = f.Timestamp; firstVms = sw.ElapsedMilliseconds; } lastV = f.Timestamp;
                if (f.Codec == (int)OMTCodec.UYVY && f.Data != IntPtr.Zero)
                    foreach (var p in probes)
                    {
                        var xy = p.Split(','); int x = int.Parse(xy[0]) & ~1, y = int.Parse(xy[1]);
                        if (x + 1 >= f.Width || y >= f.Height) continue;
                        byte[] px = new byte[4];
                        Marshal.Copy(f.Data + y * f.Stride + x * 2, px, 0, 4);
                        double U = px[0] - 128, Y = (px[1] - 16) * 1.164, V = px[2] - 128;
                        int R = (int)Math.Clamp(Y + 1.793 * V, 0, 255), G = (int)Math.Clamp(Y - 0.213 * U - 0.533 * V, 0, 255), B = (int)Math.Clamp(Y + 2.112 * U, 0, 255);
                        colors[p] = $"{R},{G},{B}";
                    }
            }
            else if (f.Type == OMTFrameType.Audio)
            {
                audio++; sr = f.SampleRate; ch = f.Channels;
                if (firstA < 0) firstA = f.Timestamp; lastA = f.Timestamp;
                if (f.Data != IntPtr.Zero && f.DataLength >= 4)
                {
                    float[] s = new float[Math.Min(f.DataLength / 4, f.SamplesPerChannel)];
                    Marshal.Copy(f.Data, s, 0, s.Length);
                    foreach (var v in s) audioPeak = Math.Max(audioPeak, Math.Abs(v));
                }
            }
            else if (f.Type == OMTFrameType.Metadata)
            {
                meta++;
                if (f.Data != IntPtr.Zero && f.DataLength > 0 && metas.Count < 5)
                    metas.Add(Marshal.PtrToStringUTF8(f.Data, f.DataLength).TrimEnd('\0'));
            }
        }
        var vs = r.GetVideoStatistics();
        double vspan = lastV > firstV ? (lastV - firstV) / 1e7 : 0;
        Console.WriteLine($"OMT_RESULT video={video} {w}x{h} fps_cabecera={fps:0.##} fps_medido={(vspan > 0 ? (video - 1) / vspan : 0):0.##} " +
            $"primer_video_ms={firstVms} bytes_video={vs.BytesReceived} audio={audio} sr={sr} canales={ch} pico_audio={audioPeak:0.###} " +
            $"desfase_av_ms={(firstA >= 0 && firstV >= 0 ? (firstA - firstV) / 1e4 : double.NaN):0.#} metadatos={meta}");
        foreach (var kv in colors) Console.WriteLine($"OMT_COLOR {kv.Key} RGB={kv.Value}");
        foreach (var m in metas) Console.WriteLine("OMT_META " + m.Replace("\n", " ").Replace("\r", ""));
        return video > 0 ? 0 : 1;
    }

    static int Discover(double seconds)
    {
        var d = OMTDiscovery.GetInstance();
        var sw = Stopwatch.StartNew();
        string[] last = new string[0];
        while (sw.Elapsed.TotalSeconds < seconds) { Thread.Sleep(500); last = d.GetAddresses(); }
        Console.WriteLine($"OMT_DISCOVER {last.Length} fuente(s)");
        foreach (var s in last) Console.WriteLine("OMT_SOURCE " + s);
        return 0;
    }
}
