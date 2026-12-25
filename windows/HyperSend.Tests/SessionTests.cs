using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using HyperSend.Core.Session;

namespace HyperSend.Tests;

internal sealed class Events : IReceiverEvents
{
    public bool Answer = true; public string? Code; public IncomingOffer? Offer; public Func<Task>? Hold;
    public readonly TaskCompletionSource<TransferResult> Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public readonly TaskCompletionSource<string> Failed = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public async Task<bool> OnOfferAsync(IncomingOffer o, CancellationToken ct) { Offer = o; Code = o.Code; if (Hold != null) await Hold(); return Answer; }
    public void OnProgress(Progress2 p) { }
    public void OnFinished(IncomingOffer o, TransferResult r) => Done.TrySetResult(r);
    public void OnFailed(string m) => Failed.TrySetResult(m);
}

internal sealed class Sandbox : IDisposable
{
    public readonly string Root = Path.Combine(Path.GetTempPath(), "hs2_" + Guid.NewGuid().ToString("N"));
    public string Src => Path.Combine(Root, "src"); public string Dst => Path.Combine(Root, "dst");
    public Sandbox() { Directory.CreateDirectory(Src); Directory.CreateDirectory(Dst); }
    public string Make(string rel, int size)
    {
        var p = Path.Combine(Src, rel); Directory.CreateDirectory(Path.GetDirectoryName(p)!);
        File.WriteAllBytes(p, RandomNumberGenerator.GetBytes(size)); return p;
    }
    public void Dispose() { try { Directory.Delete(Root, true); } catch { } }
    public static void Same(string a, string b) => Assert.Equal(SHA256.HashData(File.ReadAllBytes(a)), SHA256.HashData(File.ReadAllBytes(b)));
}

/// <summary>TCP relay that can damage or cut data streams. The control stream is left alone.</summary>
internal sealed class Relay : IDisposable
{
    private readonly TcpListener _l = new(IPAddress.Loopback, 0); private readonly int _to; private int _faults;
    private readonly long _after; private readonly bool _corrupt;
    public int Port => ((IPEndPoint)_l.LocalEndpoint).Port; public int FaultsLeft => _faults;
    public Relay(int to, int faults, long after, bool corrupt) { _to = to; _faults = faults; _after = after; _corrupt = corrupt; _l.Start(); _ = Loop(); }
    private async Task Loop() { try { while (true) _ = One(await _l.AcceptTcpClientAsync()); } catch { } }
    private async Task One(TcpClient c)
    {
        using var s = new TcpClient();
        try
        {
            await s.ConnectAsync(IPAddress.Loopback, _to); var a = c.GetStream(); var b = s.GetStream();
            var m = new byte[8]; await a.ReadExactlyAsync(m); await b.WriteAsync(m);
            bool bad = m.AsSpan().SequenceEqual(Proto.DatMagic) && Interlocked.Decrement(ref _faults) >= 0;
            var back = b.CopyToAsync(a); var buf = new byte[65536]; long n = 0;
            while (true)
            {
                int r = await a.ReadAsync(buf); if (r == 0) break; n += r;
                if (bad && n > _after) { if (!_corrupt) return; buf[r / 2] ^= 1; bad = false; }
                await b.WriteAsync(buf.AsMemory(0, r));
            }
            s.Client.Shutdown(SocketShutdown.Send); await back;
        }
        catch { }
        finally { c.Dispose(); }
    }
    public void Dispose() => _l.Stop();
}

public class SessionTransferTests
{
    [Fact]
    public async Task Files_folders_empty_and_tiny_files_arrive_with_names_and_contents()
    {
        using var box = new Sandbox(); var ev = new Events(); using var srv = new ReceiverServer(() => box.Dst, ev, 0);
        var big = box.Make("video.mp4", 7_345_678); var other = box.Make("notes.txt", 12);
        for (int i = 0; i < 300; i++) box.Make($"photos/set{i % 3}/img {i}.jpg", i * 37);
        File.WriteAllText(Path.Combine(box.Dst, "notes.txt"), "keep me");
        string? code = null;
        using var src = new DiskSource(new[] { big, other, Path.Combine(box.Src, "photos") });
        var res = await new TransferSender("127.0.0.1", "Test", srv.Port) { OnCode = c => code = c }.SendAsync(src);
        var got = await ev.Done.Task.WaitAsync(TimeSpan.FromSeconds(20));
        Assert.Equal(code, ev.Code); Assert.Matches("^[0-9]{6}$", code); Assert.Equal(302, got.SavedPaths.Count);
        Assert.Equal(src.Files.Sum(f => f.Size), res.Bytes);
        Sandbox.Same(big, Path.Combine(box.Dst, "video.mp4")); Sandbox.Same(other, Path.Combine(box.Dst, "notes (1).txt"));
        Assert.Equal("keep me", File.ReadAllText(Path.Combine(box.Dst, "notes.txt")));
        for (int i = 0; i < 300; i++) Sandbox.Same(Path.Combine(box.Src, $"photos/set{i % 3}/img {i}.jpg"), Path.Combine(box.Dst, $"photos/set{i % 3}/img {i}.jpg"));
    }

    [Fact]
    public async Task Only_empty_files_still_complete()
    {
        using var box = new Sandbox(); var ev = new Events(); using var srv = new ReceiverServer(() => box.Dst, ev, 0);
        using var src = new DiskSource(new[] { box.Make("empty.txt", 0) });
        await new TransferSender("127.0.0.1", "Test", srv.Port).SendAsync(src).WaitAsync(TimeSpan.FromSeconds(10));
        Assert.Equal(0, new FileInfo(Path.Combine(box.Dst, "empty.txt")).Length);
    }

    [Fact]
    public async Task Declining_tells_the_sender_and_the_receiver_can_be_used_again()
    {
        using var box = new Sandbox(); var ev = new Events { Answer = false }; using var srv = new ReceiverServer(() => box.Dst, ev, 0);
        using var src = new DiskSource(new[] { box.Make("a.bin", 100) });
        var e = await Assert.ThrowsAsync<TransferException>(() => new TransferSender("127.0.0.1", "Test", srv.Port).SendAsync(src));
        Assert.Equal("Declined", e.Message); Assert.Empty(Directory.GetFiles(box.Dst));
        ev.Answer = true;
        for (int i = 0; ; i++)
            try { await new TransferSender("127.0.0.1", "Test", srv.Port).SendAsync(src); break; }
            catch (TransferException) when (i < 20) { await Task.Delay(100); }
        Assert.True(File.Exists(Path.Combine(box.Dst, "a.bin")));
    }

    [Fact]
    public async Task A_second_sender_is_told_the_device_is_busy()
    {
        using var box = new Sandbox(); var gate = new TaskCompletionSource(); var ev = new Events { Hold = () => gate.Task };
        using var srv = new ReceiverServer(() => box.Dst, ev, 0);
        using var s1 = new DiskSource(new[] { box.Make("a.bin", 100) }); using var s2 = new DiskSource(new[] { box.Make("b.bin", 100) });
        var first = new TransferSender("127.0.0.1", "One", srv.Port).SendAsync(s1);
        while (ev.Offer == null) await Task.Delay(10);
        var e = await Assert.ThrowsAsync<TransferException>(() => new TransferSender("127.0.0.1", "Two", srv.Port).SendAsync(s2));
        Assert.Contains("busy", e.Message); gate.SetResult(); await first;
    }
}

public class SessionFaultTests
{
    [Theory] [InlineData(false)] [InlineData(true)]
    public async Task Dropped_or_corrupted_streams_recover_without_damage(bool corrupt)
    {
        using var box = new Sandbox(); var ev = new Events(); using var srv = new ReceiverServer(() => box.Dst, ev, 0);
        using var relay = new Relay(srv.Port, 5, 2_500_000, corrupt); var f = box.Make("big.bin", 60_000_001);
        using var src = new DiskSource(new[] { f });
        await new TransferSender("127.0.0.1", "Test", relay.Port).SendAsync(src).WaitAsync(TimeSpan.FromSeconds(40));
        Assert.True(relay.FaultsLeft <= 0); Sandbox.Same(f, Path.Combine(box.Dst, "big.bin"));
    }
}

public class SessionResumeTests
{
    [Fact]
    public async Task Cancelled_transfer_shows_no_file_then_resumes()
    {
        using var box = new Sandbox(); var ev = new Events(); var f = box.Make("big.bin", 50_000_000); var small = box.Make("s.txt", 5);
        using (var srv = new ReceiverServer(() => box.Dst, ev, 0))
        using (var src = new DiskSource(new[] { f, small }))
        {
            using var cts = new CancellationTokenSource(); int n = 0;
            var tx = new TransferSender("127.0.0.1", "Test", srv.Port) { BeforeChunk = (_, _) => { if (Interlocked.Increment(ref n) == 25) cts.Cancel(); Thread.Sleep(20); } };
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => tx.SendAsync(src, 4, cts.Token));
            await ev.Failed.Task.WaitAsync(TimeSpan.FromSeconds(10));
            Assert.Empty(Directory.GetFiles(box.Dst));
        }
        var ev2 = new Events(); using var srv2 = new ReceiverServer(() => box.Dst, ev2, 0); using var again = new DiskSource(new[] { f, small });
        await new TransferSender("127.0.0.1", "Test", srv2.Port).SendAsync(again);
        var r = await ev2.Done.Task; Assert.InRange(r.Bytes, 1, 45_000_000);
        Sandbox.Same(f, Path.Combine(box.Dst, "big.bin")); Sandbox.Same(small, Path.Combine(box.Dst, "s.txt"));
    }
}

public class SessionCancelTests
{
    [Fact]
    public async Task Cancel_is_never_reported_as_a_lost_connection()
    {
        using var box = new Sandbox(); var f = box.Make("big.bin", 30_000_000);
        for (int i = 0; i < 40; i++)
        {
            string to = Path.Combine(box.Dst, i.ToString()); // a new folder, so nothing resumes
            var ev = new Events(); using var srv = new ReceiverServer(() => to, ev, 0); using var src = new DiskSource(new[] { f });
            using var cts = new CancellationTokenSource(); int n = 0;
            var tx = new TransferSender("127.0.0.1", "Test", srv.Port) { BeforeChunk = (_, _) => { if (Interlocked.Increment(ref n) == 5) cts.CancelAsync(); Thread.Sleep(3); } };
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => tx.SendAsync(src, 4, cts.Token));
            await ev.Failed.Task.WaitAsync(TimeSpan.FromSeconds(10));
        }
    }
}

public class SessionUnitTests
{
    private sealed class Hostile : ITransferSource
    {
        public IReadOnlyList<ManifestEntry> Files { get; init; } = Array.Empty<ManifestEntry>(); public byte[] TransferId { get; } = new byte[16];
        public void Read(int f, long o, Span<byte> d) => d.Fill(65); public void Dispose() { }
    }

    [Theory] [InlineData("../evil.txt")] [InlineData("a/../../evil.txt")] [InlineData("..\\evil.txt")]
    public async Task Paths_that_escape_the_folder_are_refused(string path)
    {
        using var box = new Sandbox(); var ev = new Events(); using var srv = new ReceiverServer(() => box.Dst, ev, 0);
        using var src = new Hostile { Files = new[] { new ManifestEntry(path, 4) } };
        await Assert.ThrowsAsync<TransferException>(() => new TransferSender("127.0.0.1", "Test", srv.Port).SendAsync(src));
        Assert.Empty(Directory.GetFiles(box.Root, "evil*", SearchOption.AllDirectories));
    }

    [Theory] [InlineData("Shot 10:30?.png", "Shot 10_30_.png")] [InlineData("CON.txt", "_CON.txt")] [InlineData("/etc/x. ", "etc/x")] [InlineData("C:\\x\\y", "C_/x/y")]
    public void Names_are_made_valid(string from, string to) => Assert.Equal(to, SafeNames.Clean(from));

    [Fact]
    public void Layout_covers_every_byte_exactly_once()
    {
        var rnd = new Random(7);
        for (int round = 0; round < 50; round++)
        {
            var files = Enumerable.Range(0, 60).Select(i => new ManifestEntry("f" + i, rnd.Next(3) switch { 0 => 0, 1 => rnd.Next(500), _ => rnd.Next(300_000) })).ToList();
            var l = new Layout(files, 65536); var next = new long[files.Count];
            for (int c = 0; c < l.ChunkCount; c++)
            {
                int at = 0;
                foreach (var s in l.Segments(c)) { Assert.Equal(at, s.ChunkOffset); Assert.Equal(next[s.File], s.FileOffset); next[s.File] += s.Length; at += s.Length; }
                Assert.Equal(l.ChunkLength(c), at);
            }
            Assert.Equal(files.Select(f => f.Size), next);
        }
    }

    [Fact]
    public async Task Speed_test_reports_every_setting_and_writes_nothing()
    {
        using var box = new Sandbox(); var ev = new Events(); using var srv = new ReceiverServer(() => box.Dst, ev, 0);
        var r = await new TransferSender("127.0.0.1", "Test", srv.Port).SpeedTestAsync(new[] { 1, 4 }, 0.3);
        Assert.Equal(new[] { 1, 4 }, r.Select(x => x.Streams)); Assert.All(r, x => Assert.True(x.MBps > 50)); Assert.Empty(Directory.GetFileSystemEntries(box.Dst));
    }
}
