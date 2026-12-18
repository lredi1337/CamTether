using System.Buffers.Binary;
using System.IO;
using System.IO.MemoryMappedFiles;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using CamTether.Server;
using CamTether.Server.Net;
using CamTether.Server.Video;

// Самопроверка CamTether: преобразование кадров, декодер H.264, общая память камеры, протокол и путь видео
// от «телефона» до виртуальной камеры. Камеру в системе не регистрирует.

int failed = 0, passed = 0;
void Check(bool ok, string what)
{
    if (ok) { passed++; Console.WriteLine("  ok   " + what); }
    else { failed++; Console.ForegroundColor = ConsoleColor.Red; Console.WriteLine("  FAIL " + what); Console.ResetColor(); }
}

Console.OutputEncoding = Encoding.UTF8;
NativeFiles.InstallResolver();

// --serve [секунд]: сервер без окна на порту 59130, телефоны подтверждаются сами (проверка с настоящим телефоном)
if (args.Length > 0 && args[0] == "--serve")
{
    int seconds = args.Length > 1 && int.TryParse(args[1], out var sec) ? sec : 60;
    var st = new AppSettings { NoSave = true, RequireApproval = true, ServerName = "SELFTEST-SERVE" };
    var srv = new CamServer(st);
    srv.Log += Console.WriteLine;
    srv.ApprovalHandler = s => { Console.WriteLine($"подтверждаю {s.DeviceName}"); return Task.FromResult(true); };
    VirtualCam.Output.Open();
    srv.Start();
    var stop = Environment.TickCount64 + seconds * 1000L;
    while (Environment.TickCount64 < stop)
    {
        Thread.Sleep(1000);
        foreach (var s in srv.Sessions)
            Console.WriteLine($"  {s.DeviceName}: {(s.Streaming ? $"{s.StreamWidth}x{s.StreamHeight}" : "пауза")} rot={s.Video.PhoneRotation} " +
                $"fps={s.Video.Fps:0.0} kbps={s.Video.Kbps:0} rtt={s.RttMs} bat={s.Battery} active={srv.ActiveId == s.Id} standby={s.Standby} demand={s.Demand} reader={VirtualCam.Output.ReaderAgeMs} written={VirtualCam.Output.Written}");
    }
    srv.Stop(); VirtualCam.Output.Dispose();
    return 0;
}

// --feed [секунд]: крутить тестовое видео в виртуальную камеру (проверка камеры в Zoom, OBS, браузере без телефона)
if (args.Length > 0 && args[0] == "--feed")
{
    int seconds = args.Length > 1 && int.TryParse(args[1], out var sec) ? sec : 30;
    var clip = SplitAccessUnits(File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, "testdata", "test.h264")));
    using var outp = new FrameOutput();
    if (!outp.Open()) { Console.WriteLine("общая память не создана"); return 1; }
    Console.WriteLine($"Тестовое видео идёт в камеру «CamTether» {seconds} с…");
    var buf = new byte[640 * 368 * 3 / 2];
    var until = Environment.TickCount64 + seconds * 1000L;
    unsafe
    {
        while (Environment.TickCount64 < until)
        {
            var dec = Codec.ctd_create(640, 360);
            foreach (var (au, _) in clip)
            {
                int r, w, h;
                fixed (byte* p = au) fixed (byte* o = buf) r = Codec.ctd_decode(dec, p, au.Length, 0, o, buf.Length, out w, out h);
                if (r > 0) outp.Write(buf, w, h, 0, false, 30);
                Thread.Sleep(33);
                if (Environment.TickCount64 >= until) break;
            }
            Codec.ctd_destroy(dec);
        }
    }
    return 0;
}

// ───────── 1. Преобразование кадров ─────────
Console.WriteLine("Преобразование кадров:");
unsafe
{
    // NV12 8×4: яркость = 10·x + y (метка положения), цветность — 100+x, 200+y
    int W = 8, H = 4;
    var src = new byte[W * H * 3 / 2];
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) src[y * W + x] = (byte)(10 * x + y + 16);
    for (int y = 0; y < H / 2; y++) for (int x = 0; x < W / 2; x++) { src[W * H + y * W + x * 2] = (byte)(100 + x); src[W * H + y * W + x * 2 + 1] = (byte)(200 + y); }
    byte Y(byte[] b, int w, int x, int y) => b[y * w + x];

    var d = new byte[src.Length];
    fixed (byte* s = src) fixed (byte* p = d) Codec.ct_render(s, W, H, 0, 0, p, W, H, W, 0, 0);
    Check(d.AsSpan().SequenceEqual(src), "NV12 → NV12 без поворота — точная копия");

    // поворот на 90° по часовой: прямой кадр 4×8, его левый верхний угол — левый нижний угол исходного
    var r = new byte[4 * 8 * 3 / 2];
    fixed (byte* s = src) fixed (byte* p = r) Codec.ct_render(s, W, H, 90, 0, p, 4, 8, 4, 0, 0);
    Check(Y(r, 4, 0, 0) == Y(src, W, 0, H - 1) && Y(r, 4, 3, 0) == Y(src, W, 0, 0) && Y(r, 4, 0, 7) == Y(src, W, 7, H - 1),
        "поворот 90°: углы на своих местах");
    fixed (byte* s = src) fixed (byte* p = r) Codec.ct_render(s, W, H, 270, 0, p, 4, 8, 4, 0, 0);
    Check(Y(r, 4, 0, 0) == Y(src, W, 7, 0) && Y(r, 4, 3, 7) == Y(src, W, 0, H - 1), "поворот 270°: углы на своих местах");
    fixed (byte* s = src) fixed (byte* p = d) Codec.ct_render(s, W, H, 180, 1, p, W, H, W, 0, 0);
    Check(Y(d, W, 0, 0) == Y(src, W, 0, H - 1) && Y(d, W, 7, 3) == Y(src, W, 7, 0), "180° + зеркало = отражение по вертикали");

    // вписывание: 8×4 в 8×8 — поля сверху и снизу чёрные (Y = 16, UV = 128)
    var lb = new byte[8 * 8 * 3 / 2];
    fixed (byte* s = src) fixed (byte* p = lb) Codec.ct_render(s, W, H, 0, 0, p, 8, 8, 8, 0, 0);
    Check(lb[0] == 16 && lb[7 * 8 + 7] == 16 && lb[2 * 8 + 0] == Y(src, W, 0, 0) && lb[64] == 128, "поля при другом соотношении сторон");

    // RGB24 снизу вверх: верхняя строка картинки — последняя в буфере
    var rgb = new byte[8 * 3 * 4];
    fixed (byte* s = src) fixed (byte* p = rgb) Codec.ct_render(s, W, H, 0, 0, p, 8, 4, 24, 3, 1);
    var top = new byte[8 * 3 * 4];
    fixed (byte* s = src) fixed (byte* p = top) Codec.ct_render(s, W, H, 0, 0, p, 8, 4, 24, 3, 0);
    Check(rgb.AsSpan(3 * 24, 24).SequenceEqual(top.AsSpan(0, 24)), "RGB24 снизу вверх");

    // YUY2: Y0 U Y1 V
    var yuy = new byte[8 * 2 * 4];
    fixed (byte* s = src) fixed (byte* p = yuy) Codec.ct_render(s, W, H, 0, 0, p, 8, 4, 16, 2, 0);
    Check(yuy[0] == Y(src, W, 0, 0) && yuy[1] == 100 && yuy[2] == Y(src, W, 1, 0) && yuy[3] == 200, "YUY2: порядок байтов");
}

// ───────── 2. Декодер H.264 ─────────
Console.WriteLine("Декодер H.264 (Media Foundation):");
string testFile = Path.Combine(AppContext.BaseDirectory, "testdata", "test.h264");
var aus = SplitAccessUnits(File.ReadAllBytes(testFile));
Check(aus.Count == 60 && aus[0].key && aus[30].key && !aus[1].key, $"тестовый поток: {aus.Count} кадров, ключевые — 0 и 30");
unsafe
{
    var dec = Codec.ctd_create(640, 360);
    Check(dec != IntPtr.Zero, "декодер создан");
    var outBuf = new byte[3840 * 2160 * 3 / 2];
    int frames = 0, w = 0, h = 0;
    foreach (var (au, _) in aus)
    {
        int r;
        fixed (byte* p = au) fixed (byte* o = outBuf) r = Codec.ctd_decode(dec, p, au.Length, frames * 333333L, o, outBuf.Length, out w, out h);
        if (r > 0) frames++;
    }
    Check(frames >= 58, $"декодировано {frames} из 60 (низкая задержка: кадр на выходе сразу)");
    Check(w == 640 && h == 360, $"видимый размер {w}×{h} (буфер декодера выровнен до 368 строк)");
    // testsrc2: верхний левый угол — не чёрный и не мусор (яркость в разумных пределах)
    Check(outBuf[0] > 16 && outBuf[640 * 360] is > 16 and < 240, "кадр не пустой");
    Codec.ctd_destroy(dec);
}

// ───────── 3. Общая память ─────────
Console.WriteLine("Общая память виртуальной камеры:");
{
    using var o = new FrameOutput();
    Check(o.Open(), "создана");
    var frame = new byte[640 * 360 * 3 / 2];
    frame[0] = 77;
    o.Write(frame, 640, 360, 90, true, 30);
    using var mm = MemoryMappedFile.OpenExisting("CamTetherFrame_v1", MemoryMappedFileRights.Read);
    using var v = mm.CreateViewAccessor(0, 0, MemoryMappedFileAccess.Read);
    uint magic = v.ReadUInt32(0), off = v.ReadUInt32(4);
    int seq = v.ReadInt32(8);
    uint fw = v.ReadUInt32(12), fh = v.ReadUInt32(16);
    int rot = v.ReadInt32(20), mir = v.ReadInt32(24);
    long tick = v.ReadInt64(32);
    Check(magic == 0x31465443 && fw == 640 && fh == 360 && rot == 90 && mir == 1 && seq % 2 == 0 && seq > 0, "заголовок: размер, поворот, seqlock");
    Check(v.ReadByte(off) == 77 && Math.Abs(Environment.TickCount64 - tick) < 2000, "данные кадра и время записи");
    o.Idle();
    Check(v.ReadInt64(32) == 0, "нет телефона — время записи 0 (камера показывает заставку)");
    o.SetState(1);
    Check(v.ReadUInt32(44) == 1, "состояние для заставки «Включаем камеру телефона»");
    o.SetState(0);

    // отметки читателей: фильтр в Zoom/браузере пишет время чтения — по нему ПК будит телефон
    Check(o.ReaderAgeMs < 0 || o.ReaderAgeMs > 1500, "камеру никто не читал");
    using (var rm = MemoryMappedFile.OpenExisting("CamTetherReaders_v1", MemoryMappedFileRights.ReadWrite))
    using (var ra = rm.CreateViewAccessor(0, 16))
    {
        Check(ra.ReadUInt32(0) == 0x31524443, "общая память отметок создана");
        ra.Write(8, Environment.TickCount64);
        Check(o.ReaderAgeMs is >= 0 and < 1000, $"отметка чтения видна программе ({o.ReaderAgeMs} мс)");
        ra.Write(8, long.MaxValue);
        Check(o.ReaderAgeMs == -1, "мусорная отметка не считается чтением");
        ra.Write(8, 0L);
        Check(Label("CamTetherReaders_v1").Contains("LW") && !Label("CamTetherReaders_v1").Contains("NW"),
            $"отметки может писать и браузер (низкий уровень целостности): {Label("CamTetherReaders_v1")}");
    }
    var fl = Label("CamTetherFrame_v1");
    Check(fl.Contains("LW") && fl.Contains("NW"), $"кадры браузер только читает (метка «низкий», без записи): {fl}");
    foreach (var n in new[] { "CamTetherFrame_v1", "CamTetherReaders_v1" })
    {
        var d = Dacl(n);
        Check(!d.Contains(";;;WD)") && d.Contains(";;;S-1-5-5-"), $"{n}: доступ только у программ этого входа, не у других пользователей ПК: {d}");
    }
}

// ───────── доверенные телефоны в settings.json ─────────
Console.WriteLine("Настройки:");
{
    var t = new TrustedDevice { Id = "dev-x", Name = "Phone", Token = "secret-token-1234" };
    var json = System.Text.Json.JsonSerializer.Serialize(t);
    var back = System.Text.Json.JsonSerializer.Deserialize<TrustedDevice>(json)!;
    Check(!json.Contains("secret-token-1234") && back.Token == "secret-token-1234", "токен в файле зашифрован (DPAPI) и читается обратно");
    var legacy = System.Text.Json.JsonSerializer.Deserialize<TrustedDevice>("{\"Id\":\"dev-y\",\"Token\":\"old-plain\"}")!;
    Check(legacy.Token == "old-plain" && !System.Text.Json.JsonSerializer.Serialize(legacy).Contains("old-plain"),
        "файл прежнего формата (токен открытым текстом) читается и пересохраняется зашифрованным");
    var st0 = new AppSettings { NoSave = true };
    Check(!System.Text.Json.JsonSerializer.Serialize(st0).Contains(st0.PairKey), "ключ QR-кода в файл не пишется");
}

// ───────── совместимость с телефоном: те же векторы проверяет android/app/src/test (ProtocolTest.kt) ─────────
Console.WriteLine("Совместимость с телефоном:");
{
    string Hex(byte[] b) => Convert.ToHexString(b).ToLowerInvariant();
    var dh = Enumerable.Range(1, 32).Select(i => (byte)i).ToArray();
    var epk = Enumerable.Range(0, 65).Select(i => (byte)(i * 3)).ToArray();
    var nc = Enumerable.Range(0, 32).Select(i => (byte)(200 - i)).ToArray();
    var th = Handshake.Transcript(Encoding.UTF8.GetBytes("{\"t\":\"hello\"}"), Encoding.UTF8.GetBytes("{\"t\":\"challenge\"}"), epk, nc);
    Check(Hex(Handshake.Commit(epk, nc)) == "40d86cee9187aed24d298d5818b6a17cb4949748284ff508758de1747ac8f6f3"
        && Hex(th) == "e54c7397dca0de2b581a2f8a397ebb04ee5baabd6b73a2e7c7324f0077f8a708", "commit и хеш рукопожатия — как на телефоне");
    var k = Handshake.Derive(dh, Handshake.ModePair, "0123456789abcdef01234567", th);
    Check(Hex(k.C2S) == "57571d3d4baf76e37160b7f305350a2cfdb9e42eebc5f7f21d5a978151d54778"
        && Hex(k.S2C) == "fe5742b9132f284926becae942353b03ca30a9bef083016dd69fa446c710bd17"
        && Hex(k.Proof) == "d38eb1e35821432a4a153b6eeefc2b148a6b100261064edd97050222580c06a8" && k.Sas == "169 439", "ключи сессии и код сверки — как на телефоне");
    using var fc = new FrameCipher(Enumerable.Range(0, 32).Select(i => (byte)i).ToArray());
    Check(Hex(fc.Seal(Proto.FrameJson, "{}"u8)) == "0300130fc7c8a340651d21f25bd3293f78bc73c549ea", "шифрованный кадр — как на телефоне");
}

// ───────── 4. Протокол ─────────
Console.WriteLine("Протокол:");
int port = 47000 + Random.Shared.Next(0, 2000);
var settings = new AppSettings { NoSave = true, Port = port, DiscoveryPort = port + 1, RequireApproval = true, ServerName = "SELFTEST" };
var server = new CamServer(settings);
bool allow = true;
int asked = 0;
server.ApprovalHandler = async s => { Interlocked.Increment(ref asked); await Task.Delay(100); return allow; };
VirtualCam.Output.Open();
server.Start();

try
{
    using (var u = new UdpClient())
    {
        var req = Encoding.ASCII.GetBytes(Proto.DiscoverRequest);
        u.Send(req, req.Length, new IPEndPoint(IPAddress.Loopback, port + 1));
        u.Client.ReceiveTimeout = 2000;
        IPEndPoint? ep = null;
        var reply = JsonNode.Parse(Encoding.UTF8.GetString(u.Receive(ref ep)))!;
        Check((string?)reply["t"] == "server" && (int?)reply["port"] == port && (string?)reply["name"] == "SELFTEST" && (int?)reply["proto"] == 1,
            "обнаружение отвечает (proto 1)");
    }

    // новое устройство → код сверки → разрешено → welcome с токеном → видео
    string token;
    byte[] sniffedFirst;
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-1", "Test Phone", Handshake.ModeNew, null);
        Check((string?)ch["t"] == "challenge" && (string?)ch["id"] == settings.ServerId, "hello → challenge с id сервера");
        var m1 = await c.Read();
        Check((string?)m1["t"] == "pending" && c.Encrypted, "новое устройство ждёт разрешения (ответ уже зашифрован)");
        var ss = server.Sessions.FirstOrDefault();
        Check(ss != null && ss.PairCode == c.Sas && c.Sas!.Length == 7, $"код сверки на ПК и телефоне совпадает ({c.Sas})");
        // видео до разрешения не принимается
        c.SendJson(Stream(true));
        c.SendVideo(0, aus[0].au, true, 0, 60000);
        await Task.Delay(100);
        Check(ss!.Video.FrameCount == 0 && !ss.Streaming, "видео до разрешения игнорируется");
        var m2 = await c.Read();
        Check((string?)m2["t"] == "welcome" && !string.IsNullOrEmpty((string?)m2["token"]), "после разрешения — welcome с токеном");
        token = (string)m2["token"]!;
        Check(asked == 1, "пользователя спросили один раз");

        // сначала P-кадр без ключевого: сервер просит ключевой
        c.SendJson(Stream(true));
        await Task.Delay(100);
        Check(ss.Streaming && server.ActiveId == ss.Id && ss.Video.Active, "stream → телефон стал источником камеры");
        c.SendVideo(1, aus[1].au, false, 33333, 60000);
        var kf = await c.ReadUntil("keyframe");
        Check(kf != null, "кадр без ключевого → сервер просит ключевой");

        // весь поток: части по 1000 байт (кадр собирается из многих кусков) и по 60000
        long written0 = VirtualCam.Output.Written;
        for (int i = 0; i < aus.Count; i++)
        {
            c.SendVideo((uint)(i + 10), aus[i].au, aus[i].key, (ulong)(i * 33333), i % 2 == 0 ? 1000 : 60000);
            if (i % 10 == 9) await Task.Delay(20); // пачки по 10 кадров — как после заминки Wi-Fi
        }
        await WaitFor(() => ss.Video.FrameCount >= 58, 5000);
        Check(ss.Video.FrameCount >= 58 && ss.Video.Width == 640 && ss.Video.Height == 360, $"сервер собрал и декодировал {ss.Video.FrameCount} кадров 640×360");
        Check(VirtualCam.Output.Written - written0 >= 58, $"кадры ушли в виртуальную камеру ({VirtualCam.Output.Written - written0})");

        // повреждённая часть кадра (обрыв последовательности частей) — кадр отбрасывается, соединение живо
        c.SendRawVideoChunk(Proto.VideoChunk(500, Proto.VideoFirst, 0, aus[0].au.AsSpan(0, 100)));
        c.SendRawVideoChunk(Proto.VideoChunk(501, Proto.VideoLast, 0, aus[0].au.AsSpan(100, 100)));
        c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = 42, ["rtt"] = 7, ["bat"] = 81 });
        var pong = await c.ReadUntil("pong");
        Check(pong != null && (int?)pong["ts"] == 42 && ss.RttMs == 7 && ss.Battery == 81, "части разных кадров не склеиваются; ping/pong, пинг и заряд телефона");

        // команды телефону
        ss.SwitchCamera();
        var cam = await c.ReadUntil("cam");
        Check(cam != null && (string?)cam["facing"] == "front", "команда «сменить камеру»");
        ss.SetTorch(true);
        var torch = await c.ReadUntil("torch");
        Check(torch != null && (bool?)torch["on"] == true, "команда «фонарик»");

        // поворот: телефон 90°, на ПК +90° и зеркало → 180° с отражением
        settings.UserRotation = 90; settings.Mirror = true;
        var js = Stream(true); js["rot"] = 90;
        c.SendJson(js);
        await Task.Delay(100);
        Check(ss.Video.Transform == (180, true), $"поворот телефона и ПК складываются: {ss.Video.Transform}");
        settings.UserRotation = 0; settings.Mirror = false;

        // камеру никто не открыл и окна с превью нет → через 5 с телефон на паузу; программа открыла камеру → просыпается
        server.PreviewWanted = false;
        Check(await WaitDemand(c, false, 9000), "камеру никто не открыл — телефону «пауза» (demand off)");
        var sj = Stream(true); sj["standby"] = true;
        c.SendJson(sj);
        await Task.Delay(150);
        Check(ss.Streaming && ss.Standby && server.ActiveId == ss.Id, "на паузе телефон остаётся источником камеры");
        c.SendJson(new JsonObject { ["t"] = "stream", ["on"] = true, ["standby"] = true, ["w"] = 0, ["h"] = 0, ["cam"] = "back" });
        await Task.Delay(150);
        Check(ss.Streaming && server.ActiveId == ss.Id, "телефон на паузе с самого подключения (размер ещё неизвестен) — тоже источник камеры");
        using (var mmf = MemoryMappedFile.OpenExisting("CamTetherFrame_v1", MemoryMappedFileRights.Read))
        using (var va = mmf.CreateViewAccessor(0, 64, MemoryMappedFileAccess.Read))
            Check(va.ReadUInt32(44) == 1, "камера показывает «Включаем камеру телефона…»");
        using (var rm = MemoryMappedFile.OpenExisting("CamTetherReaders_v1", MemoryMappedFileRights.ReadWrite))
        using (var ra = rm.CreateViewAccessor(0, 16))
        {
            ra.Write(8, Environment.TickCount64);
            Check(await WaitDemand(c, true, 3000), "программа открыла камеру — телефон просыпается за доли секунды (demand on)");
        }
        settings.PhoneStandby = false;
        await Task.Delay(400);
        Check(ss.Demand, "«беречь батарею» выключено — телефон снимает всегда");
        settings.PhoneStandby = true;

        // пауза — камера показывает заставку
        c.SendJson(Stream(false));
        await Task.Delay(100);
        Check(!ss.Streaming && !ss.Video.Active, "stream on=false → пауза, камера на заставке");
        sniffedFirst = c.Sniffed;
    }
    await Task.Delay(300);
    Check(server.Sessions.Length == 0 && server.ActiveId == 0, "сессия удалена, активного телефона нет");
    Check(!Contains(sniffedFirst, Encoding.UTF8.GetBytes(token)), "в перехваченном трафике сопряжения нет токена");
    Check(!Contains(sniffedFirst, aus[5].au.AsSpan(0, 64).ToArray()), "видео в перехваченном трафике зашифровано");

    // повторное подключение: вход по запросу-ответу, токен по сети не идёт
    byte[] helloFrame, authFrame, sniffed;
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        var m = await c.Read();
        Check((string?)m["t"] == "welcome" && m["token"] == null && asked == 1, "известное устройство пускается сразу, без нового токена");
        c.SendJson(new JsonObject { ["t"] = "stream", ["on"] = "да", ["w"] = "x" }); // поля не того типа
        c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = 7 });
        var pg = await c.ReadUntil("pong");
        Check(pg != null, "сообщение с полем не того типа не рвёт соединение");
        c.SendJson(new JsonObject { ["t"] = "bye" });
        helloFrame = c.SentFrames[0];
        authFrame = c.SentFrames[1];
        sniffed = c.Sniffed;
    }
    Check(!Contains(sniffed, Encoding.UTF8.GetBytes(token)), "токен не передаётся при входе");

    await Task.Delay(100);
    using (var c = await Client.Connect(port))
    {
        c.SendRaw(helloFrame);
        var ch = await c.Read();
        c.SendRaw(authFrame);
        var m = await c.Read();
        Check((string?)ch["t"] == "challenge" && (string?)m["t"] == "error" && (string?)m["code"] == "auth", "повтор перехваченного входа → error auth");
        Check(await c.IsClosed(), "…и соединение закрыто");
    }

    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Stranger", Handshake.ModeToken, "wrong");
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "auth", "чужой токен → error auth, без окна «Разрешить»");
    }
    using (var c = await Client.Connect(port))
    {
        c.BreakCommit = true;
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "auth", "ключ не совпал с commit → error auth");
    }

    // испорченный зашифрованный кадр рвёт соединение; открытый кадр после рукопожатия — тоже
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        await c.Read();
        c.TamperNext = true;
        c.SendJson(Stream(true));
        Check(await c.IsClosed(), "изменённый TCP-кадр → соединение разорвано");
    }
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        await c.Read();
        c.SendRaw(Proto.MakeJsonFrame(Stream(true)));
        Check(await c.IsClosed(), "открытый кадр после рукопожатия → соединение разорвано");
    }

    // новое устройство + отказ
    allow = false;
    await Task.Delay(200);
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-x", "Stranger", Handshake.ModeNew, null);
        var m1 = await c.Read();
        var m2 = await c.Read();
        Check((string?)m1["t"] == "pending" && (string?)m2["t"] == "error" && (string?)m2["code"] == "denied", "новое устройство → запрос → отказ");
    }
    int askedBefore = asked;
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-y", "Stranger", Handshake.ModeNew, null);
        var m = await c.Read();
        Check((string?)m["t"] == "error" && asked == askedBefore, "после отказа тот же IP 30 с не может снова вызвать окно «Разрешить»");
    }

    // ключ из QR-кода
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-qr0", "QR Phone", Handshake.ModePair, settings.PairKey);
        var m = await c.Read();
        Check((bool?)ch["pair"] == false && (string?)m["t"] == "error", "ключ из QR-кода не действует, если QR не открывали");
    }
    string oldKey = settings.PairKey;
    string qrKey = settings.BeginPairing(TimeSpan.FromMinutes(1));
    Check(qrKey != oldKey, "каждый показ QR-кода — новый ключ");
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-qr-old", "QR Phone", Handshake.ModePair, oldKey);
        var m = await c.Read();
        Check((bool?)ch["pair"] == true && (string?)m["t"] == "error" && (string?)m["code"] == "auth",
            "ключ из прежнего (сфотографированного) QR-кода не действует и при открытом окне");
    }
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-qr", "QR Phone", Handshake.ModePair, qrKey);
        var m = await c.Read();
        Check((bool?)ch["pair"] == true && (string?)m["t"] == "welcome" && settings.IsTrusted("dev-qr", (string?)m["token"]),
            "ключ из QR-кода → сразу доверенное устройство");
        Check(!Contains(c.Sniffed, Encoding.UTF8.GetBytes(qrKey)), "ключ из QR-кода по сети не передаётся");
    }
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-qr2", "QR Phone 2", Handshake.ModePair, qrKey);
        var m = await c.Read();
        Check((bool?)ch["pair"] == false && (string?)m["t"] == "error" && !settings.IsTrusted("dev-qr2", "x") && settings.TokenOf("dev-qr2") == null,
            "ключ из QR-кода одноразовый: второй телефон по тому же коду не входит");
    }
    qrKey = settings.BeginPairing(TimeSpan.FromMinutes(10));
    settings.ShortenPairing(TimeSpan.Zero);
    await Task.Delay(20);
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-qr3", "QR Phone 3", Handshake.ModePair, qrKey);
        var m = await c.Read();
        Check((bool?)ch["pair"] == false && (string?)m["t"] == "error", "окно с QR-кодом закрыто (и минута прошла) — ключ не действует");
    }

    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 2, ["id"] = "x", ["commit"] = Proto.B64(Handshake.Random(32)) });
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "proto", "чужая версия протокола (MouseTether v2) → error proto");
    }

    using (var c = await Client.Connect(port))
    {
        await Task.Delay(200);
        Check(server.Sessions.Length == 1, "молчащий клиент подключён…");
        await Task.Delay(7500);
        Check(server.Sessions.Length == 0, "…и отключён через 5–6 с");
    }
}
catch (Exception ex)
{
    Check(false, "исключение: " + ex);
}
finally { server.Stop(); VirtualCam.Output.Dispose(); }

Console.WriteLine();
Console.WriteLine(failed == 0 ? $"ВСЁ ОК: {passed} проверок" : $"ОШИБОК: {failed} из {passed + failed}");
return failed == 0 ? 0 : 1;

static JsonObject Stream(bool on) => new()
{
    ["t"] = "stream", ["on"] = on, ["w"] = 640, ["h"] = 360, ["fps"] = 30, ["rot"] = 0, ["mirror"] = false,
    ["cam"] = "back", ["cams"] = new JsonArray("back", "front"), ["hasTorch"] = true, ["torch"] = false, ["bitrate"] = 800000,
};

static bool Contains(byte[] hay, byte[] needle) => hay.AsSpan().IndexOf(needle) >= 0;

/// <summary>Дождаться сообщения demand с нужным значением (предыдущие пропускаются).</summary>
static async Task<bool> WaitDemand(Client c, bool on, int ms)
{
    var t = Task.Run(async () =>
    {
        long end = Environment.TickCount64 + ms;
        while (Environment.TickCount64 < end)
        {
            JsonNode? m;
            try { m = await c.ReadUntil("demand"); }
            catch (OperationCanceledException) { continue; } // чтение ждёт не больше 3 с — ждём дальше
            if (m == null) return false;
            if ((bool?)m["on"] == on) return true;
        }
        return false;
    });
    return await Task.WhenAny(t, Task.Delay(ms)) == t && t.Result;
}

/// <summary>Метка целостности объекта ядра в виде SDDL (например, «S:(ML;;NW;;;LW)»).</summary>
static string Label(string name) => Sddl(name, 0x10);
/// <summary>Список доступа (DACL) объекта ядра в виде SDDL.</summary>
static string Dacl(string name) => Sddl(name, 0x4);

static string Sddl(string name, int LABEL_SECURITY_INFORMATION)
{
    const int SE_KERNEL_OBJECT = 6, READ_CONTROL = 0x20000;
    var h = Sec.OpenFileMappingW(READ_CONTROL, false, name);
    if (h == IntPtr.Zero) return "?";
    try
    {
        if (Sec.GetSecurityInfo(h, SE_KERNEL_OBJECT, LABEL_SECURITY_INFORMATION, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, out var sd) != 0) return "?";
        try { return Sec.ConvertSecurityDescriptorToStringSecurityDescriptorW(sd, 1, LABEL_SECURITY_INFORMATION, out var str, out _) ? str : "?"; }
        finally { Sec.LocalFree(sd); }
    }
    finally { Sec.CloseHandle(h); }
}

static async Task WaitFor(Func<bool> cond, int ms)
{
    var until = Environment.TickCount64 + ms;
    while (!cond() && Environment.TickCount64 < until) await Task.Delay(20);
}

/// <summary>Разбить Annex-B на кадры по разделителю AUD (NAL 9); ключевой — если внутри есть IDR (NAL 5).</summary>
static List<(byte[] au, bool key)> SplitAccessUnits(byte[] s)
{
    var starts = new List<int>();
    for (int i = 0; i + 4 < s.Length; i++)
        if (s[i] == 0 && s[i + 1] == 0 && s[i + 2] == 0 && s[i + 3] == 1 && (s[i + 4] & 0x1F) == 9) starts.Add(i);
    var res = new List<(byte[], bool)>();
    for (int k = 0; k < starts.Count; k++)
    {
        int a = starts[k], b = k + 1 < starts.Count ? starts[k + 1] : s.Length;
        var au = s[a..b];
        bool key = false;
        for (int i = 0; i + 3 < au.Length; i++)
            if (au[i] == 0 && au[i + 1] == 0 && au[i + 2] == 1 && (au[i + 3] & 0x1F) == 5) { key = true; break; }
        res.Add((au, key));
    }
    return res;
}

/// <summary>Телефон для самопроверки: рукопожатие, шифрованные кадры, видео частями, запись трафика («перехват»).</summary>
sealed class Client : IDisposable
{
    readonly TcpClient _tcp;
    readonly NetworkStream _s;
    readonly MemoryStream _sniff = new();
    FrameCipher? _tx, _rx;
    Client(TcpClient t) { _tcp = t; _tcp.NoDelay = true; _s = t.GetStream(); }

    public List<byte[]> SentFrames { get; } = new();
    public byte[] Sniffed { get { lock (_sniff) return _sniff.ToArray(); } }
    public string? Sas { get; private set; }
    public bool Encrypted { get; private set; }
    public bool TamperNext;
    public bool BreakCommit;

    public static async Task<Client> Connect(int port)
    {
        var t = new TcpClient();
        await t.ConnectAsync(IPAddress.Loopback, port);
        return new Client(t);
    }

    public void SendRaw(byte[] f)
    {
        lock (_sniff) _sniff.Write(f);
        SentFrames.Add(f);
        _s.Write(f);
    }

    public void SendJson(JsonObject o)
    {
        var j = Proto.Json(o);
        if (_tx != null) SendSealed(Proto.FrameJson, j);
        else SendRaw(Proto.MakeFrame(Proto.FrameJson, j));
    }

    public void SendSealed(byte kind, byte[] data)
    {
        var f = _tx!.Seal(kind, data);
        if (TamperNext) { TamperNext = false; f[^1] ^= 1; }
        SendRaw(f);
    }

    /// <summary>Кадр H.264 частями не больше chunk байт.</summary>
    public void SendVideo(uint frameNo, byte[] au, bool key, ulong pts, int chunk)
    {
        for (int off = 0; off < au.Length; off += chunk)
        {
            int n = Math.Min(chunk, au.Length - off);
            byte flags = (byte)((key ? Proto.VideoKey : 0) | (off == 0 ? Proto.VideoFirst : 0) | (off + n >= au.Length ? Proto.VideoLast : 0));
            SendSealed(Proto.FrameVideo, Proto.VideoChunk(frameNo, flags, pts, au.AsSpan(off, n)));
        }
    }

    public void SendRawVideoChunk(byte[] chunk) => SendSealed(Proto.FrameVideo, chunk);

    public async Task<JsonNode> Login(string id, string device, string mode, string? psk)
    {
        using var ecdh = new EcdhKey();
        var nc = Handshake.Random(Handshake.NonceLen);
        var epk = ecdh.Public;
        var hello = Proto.Json(new JsonObject
        {
            ["t"] = "hello", ["proto"] = Proto.Version, ["app"] = "SelfTest", ["ver"] = "1", ["device"] = device, ["id"] = id,
            ["commit"] = Proto.B64(Handshake.Commit(epk, nc)),
        });
        SendRaw(Proto.MakeFrame(Proto.FrameJson, hello));
        var (_, chBytes) = await ReadFrame();
        var ch = JsonNode.Parse(Encoding.UTF8.GetString(chBytes))!;
        if ((string?)ch["t"] != "challenge") return ch;
        var dh = ecdh.Agree(Proto.FromB64((string?)ch["epk"], Handshake.PubLen)!);
        if (BreakCommit) { using var other = new EcdhKey(); epk = other.Public; }
        var keys = Handshake.Derive(dh, mode, psk, Handshake.Transcript(hello, chBytes, epk, nc));
        SendJson(new JsonObject
        {
            ["t"] = "auth", ["mode"] = mode, ["epk"] = Proto.B64(epk), ["nc"] = Proto.B64(nc), ["proof"] = Proto.B64(keys.Proof),
        });
        _tx = new FrameCipher(keys.C2S);
        _rx = new FrameCipher(keys.S2C);
        Sas = keys.Sas;
        return ch;
    }

    async Task<(byte[] head, byte[] data)> ReadFrame()
    {
        using var cts = new CancellationTokenSource(3000);
        var head = new byte[3];
        await _s.ReadExactlyAsync(head, cts.Token);
        int len = BinaryPrimitives.ReadUInt16BigEndian(head.AsSpan(1));
        var buf = new byte[len];
        await _s.ReadExactlyAsync(buf, cts.Token);
        lock (_sniff) { _sniff.Write(head); _sniff.Write(buf); }
        return (head, buf);
    }

    public async Task<JsonNode> Read()
    {
        var (head, data) = await ReadFrame();
        if (head[0] == Proto.FrameSealed)
        {
            if (_rx == null || !_rx.TryOpen(head, data, out _, out data)) throw new InvalidDataException("кадр не расшифровался");
            Encrypted = true;
        }
        return JsonNode.Parse(Encoding.UTF8.GetString(data))!;
    }

    /// <summary>Читать сообщения, пока не придёт нужное (пропуская, например, просьбы о ключевом кадре).</summary>
    public async Task<JsonNode?> ReadUntil(string type)
    {
        for (int i = 0; i < 50; i++)
        {
            var m = await Read();
            if ((string?)m["t"] == type) return m;
        }
        return null;
    }

    public async Task<bool> IsClosed()
    {
        using var cts = new CancellationTokenSource(2000);
        var b = new byte[256];
        try { while (true) if (await _s.ReadAsync(b, cts.Token) == 0) return true; }
        catch (OperationCanceledException) { return false; }
        catch (IOException) { return true; }
    }

    public void Dispose() => _tcp.Dispose();
}

static class Sec
{
    [System.Runtime.InteropServices.DllImport("advapi32.dll")]
    public static extern int GetSecurityInfo(IntPtr handle, int objectType, int info, IntPtr owner, IntPtr group, IntPtr dacl, IntPtr sacl, out IntPtr sd);
    [System.Runtime.InteropServices.DllImport("advapi32.dll", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    public static extern bool ConvertSecurityDescriptorToStringSecurityDescriptorW(IntPtr sd, int rev, int info, out string str, out int len);
    [System.Runtime.InteropServices.DllImport("kernel32.dll")]
    public static extern IntPtr LocalFree(IntPtr p);
    [System.Runtime.InteropServices.DllImport("kernel32.dll", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    public static extern IntPtr OpenFileMappingW(int access, bool inherit, string name);
    [System.Runtime.InteropServices.DllImport("kernel32.dll")]
    public static extern bool CloseHandle(IntPtr h);
}
