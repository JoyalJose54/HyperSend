using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Security.Cryptography;

namespace HyperSend.Core.Session;

public sealed class TransferSender
{
    private readonly string _host, _device; private readonly int _port;
    /// <summary>Raised with the 6-digit code while waiting for the other person to accept.</summary>
    public Action<string>? OnCode; public Action<Progress2>? OnProgress;
    /// <summary>Test hook: called before every chunk with (stream slot, chunk).</summary>
    internal Action<int, int>? BeforeChunk;

    public TransferSender(string host, string deviceName, int port = Proto.TcpPort) { _host = host; _device = deviceName; _port = port; }

    public Task<TransferResult> SendAsync(ITransferSource source, int streams = Proto.DefaultStreams, CancellationToken ct = default) =>
        Task.Factory.StartNew(() => Run(source, streams, null, ct), TaskCreationOptions.LongRunning);

    public sealed record SweepPoint(int Streams, double MBps);

    /// <summary>
    /// Measures the link with generated data for each stream count. The order is run forwards then
    /// backwards so a link that drifts during the test does not favour one setting.
    /// </summary>
    public async Task<IReadOnlyList<SweepPoint>> SpeedTestAsync(int[] counts, double secondsEach = 4, CancellationToken ct = default)
    {
        var sweep = new Sweep(counts.Concat(counts.Reverse()).ToArray(), secondsEach);
        await Task.Factory.StartNew(() => Run(null, counts.Max(), sweep, ct), TaskCreationOptions.LongRunning);
        return sweep.Samples.GroupBy(x => x.Streams).Select(g => new SweepPoint(g.Key, g.Average(x => x.MBps))).ToList();
    }

    /// <summary>Prefer fewer streams unless more are clearly (3%) faster.</summary>
    public static int Best(IReadOnlyList<SweepPoint> p) { double top = p.Max(x => x.MBps); return p.Where(x => x.MBps >= top * 0.97).Min(x => x.Streams); }

    private sealed class Sweep
    {
        public readonly int[] Plan; public readonly double Each; public readonly List<SweepPoint> Samples = new(); public volatile int Allowed;
        public Sweep(int[] plan, double each) { Plan = plan; Each = each; Allowed = plan[0]; }
    }

    private TransferResult Run(ITransferSource? src, int streams, Sweep? sweep, CancellationToken ct)
    {
        streams = Math.Clamp(streams, 1, Proto.MaxStreams);
        var layout = new Layout(src?.Files ?? Array.Empty<ManifestEntry>(), Proto.ChunkSize);
        System.Net.Sockets.Socket sock;
        try { sock = SocketIo.Connect(_host, _port, 5000, ct); }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception e) { throw new TransferException("Could not reach the other device. Make sure HyperSend is open on it and both are on the same network.", e); }

        using var ch = SecureChannel.AsSender(sock);
        using var stop = new CancellationTokenSource();
        var done = new TaskCompletionSource<(long, long)>(TaskCreationOptions.RunContinuationsAsynchronously);
        var accepted = new TaskCompletionSource<WireReader>(TaskCreationOptions.RunContinuationsAsynchronously);
        // After a cancel the other side hangs up, sometimes before our own cancel is recorded. That is not a lost connection.
        void Fail(Exception e) { if (ct.IsCancellationRequested) e = new OperationCanceledException(ct); accepted.TrySetException(e); done.TrySetException(e); }

        var queue = new ConcurrentQueue<int>(); var owner = new int[layout.ChunkCount]; var acked = new ChunkMap(layout.ChunkCount);
        long moved = 0, resumed = 0; var meter = new RateMeter();

        var reader = new Thread(() =>
        {
            try
            {
                while (true)
                {
                    var (t, r) = ch.Receive();
                    switch (t)
                    {
                        case Proto.Accept: accepted.TrySetResult(r); break;
                        case Proto.Decline: case Proto.Cancel: throw new TransferException(r.Str());
                        case Proto.Ack:
                            for (int n = r.I32(); n > 0; n--)
                            {
                                int c = r.I32();
                                if (src == null) Interlocked.Add(ref moved, Proto.ChunkSize);
                                else if (c >= 0 && c < layout.ChunkCount && acked.Set(c)) Interlocked.Add(ref moved, layout.ChunkLength(c));
                            }
                            break;
                        case Proto.Complete: done.TrySetResult((r.I64(), r.I64())); return;
                    }
                }
            }
            catch (TransferException e) when (e.InnerException == null && !stop.IsCancellationRequested) { Fail(e); }
            catch (Exception e) { Fail(new TransferException("Connection to the other device was lost. Send again to continue where it stopped.", e)); }
        }) { IsBackground = true, Name = "hs-ctl" };

        var offer = new WireWriter().U8(src == null ? Proto.KindSpeedTest : Proto.KindFiles).U8((byte)streams).I32(Proto.ChunkSize)
            .Raw(src?.TransferId ?? RandomNumberGenerator.GetBytes(16)).Str(_device).I32(layout.Files.Count);
        foreach (var f in layout.Files) offer.Str(f.Path).I64(f.Size);
        ch.Send(Proto.Offer, offer.ToArray());
        reader.Start();
        var ping = new Thread(() => { try { while (!stop.Token.WaitHandle.WaitOne(1000)) ch.Send(Proto.Ping); } catch { } }) { IsBackground = true };
        ping.Start();
        using var reg = ct.Register(() =>
        {
            Task.Run(() => { try { ch.Send(Proto.Cancel, new WireWriter().Str("Cancelled by the sender").ToArray()); } catch { } Fail(new OperationCanceledException(ct)); });
        });
        var workers = new List<Thread>();
        try
        {
            OnCode?.Invoke(ch.Keys.Code);
            var ar = accepted.Task.GetAwaiter().GetResult();
            long session = ar.I64(); var have = new ChunkMap(layout.ChunkCount, ar.Raw(ar.I32()) is { Length: > 0 } b ? b : null);
            for (int i = 0; i < layout.ChunkCount; i++)
                if (have.Has(i)) { acked.Set(i); resumed += layout.ChunkLength(i); } else queue.Enqueue(i);

            using var boost = new WifiBoost();
            int nextId = 0, failures = 0; meter.Start();
            void Worker(int slot)
            {
                byte[] plain = GC.AllocateUninitializedArray<byte>(Proto.ChunkSize);
                byte[] frame = GC.AllocateUninitializedArray<byte>(8 + Proto.ChunkSize + GcmStream.Tag);
                if (src == null) RandomNumberGenerator.Fill(plain);
                while (!stop.IsCancellationRequested && !done.Task.IsCompleted)
                {
                    int id = Interlocked.Increment(ref nextId);
                    try
                    {
                        using var s = SocketIo.Connect(_host, _port, 5000, stop.Token);
                        using var kill = stop.Token.Register(() => s.Dispose());
                        var hello = new byte[52]; Proto.DatMagic.CopyTo(hello, 0);
                        BinaryPrimitives.WriteInt64BigEndian(hello.AsSpan(8), session); BinaryPrimitives.WriteInt32BigEndian(hello.AsSpan(16), id);
                        ch.Keys.StreamAuth(session, id).CopyTo(hello, 20); SocketIo.SendAll(s, hello);
                        using var gcm = new GcmStream(ch.Keys.Derive("hs2 data " + id));
                        while (!stop.IsCancellationRequested && !done.Task.IsCompleted)
                        {
                            int chunk = 0, len = Proto.ChunkSize;
                            if (sweep != null) { if (slot >= sweep.Allowed) { Thread.Sleep(5); continue; } }
                            else
                            {
                                if (!queue.TryDequeue(out chunk))
                                {
                                    // Nothing queued, but a chunk may come back if another stream drops.
                                    if (s.Poll(5000, System.Net.Sockets.SelectMode.SelectRead) && s.Available == 0) throw new TransferException("Stream closed");
                                    continue;
                                }
                                Volatile.Write(ref owner[chunk], id); len = layout.ChunkLength(chunk);
                                BeforeChunk?.Invoke(slot, chunk);
                                try { foreach (var g in layout.Segments(chunk)) src!.Read(g.File, g.FileOffset, plain.AsSpan(g.ChunkOffset, g.Length)); }
                                catch (Exception e) when (e is IOException or UnauthorizedAccessException or TransferException)
                                { Fail(new TransferException("Could not read the file: " + e.Message, e)); return; }
                            }
                            BinaryPrimitives.WriteInt32BigEndian(frame, chunk); BinaryPrimitives.WriteInt32BigEndian(frame.AsSpan(4), len);
                            gcm.Seal(plain.AsSpan(0, len), frame.AsSpan(8, len), frame.AsSpan(8 + len, GcmStream.Tag), frame.AsSpan(0, 8));
                            SocketIo.SendAll(s, frame.AsSpan(0, 8 + len + GcmStream.Tag));
                        }
                        return;
                    }
                    catch (Exception e)
                    {
                        if (stop.IsCancellationRequested || done.Task.IsCompleted) return;
                        // Only this stream's unconfirmed chunks go again.
                        for (int i = 0; i < owner.Length; i++) if (Volatile.Read(ref owner[i]) == id && !acked.Has(i)) queue.Enqueue(i);
                        if (Interlocked.Increment(ref failures) > 40) { Fail(new TransferException("The connection keeps dropping. Send again to continue where it stopped.", e)); return; }
                        Thread.Sleep(200);
                    }
                }
            }
            if (sweep != null || queue.Count > 0)
                for (int i = 0; i < (sweep != null ? streams : Math.Min(streams, queue.Count)); i++)
                { int slot = i; var t = new Thread(() => Worker(slot)) { IsBackground = true, Name = "hs-send" }; workers.Add(t); t.Start(); }

            void Report() { long m = Interlocked.Read(ref moved); OnProgress?.Invoke(meter.Sample(m, resumed + m, layout.TotalBytes)); }
            if (sweep != null)
            {
                foreach (int n in sweep.Plan)
                {
                    sweep.Allowed = n; Wait(1.0); // settle before measuring
                    long m0 = Interlocked.Read(ref moved); double t0 = meter.Seconds; Wait(sweep.Each);
                    sweep.Samples.Add(new SweepPoint(n, (Interlocked.Read(ref moved) - m0) / 1e6 / (meter.Seconds - t0)));
                }
                sweep.Allowed = 0; ch.Send(Proto.End);
                void Wait(double s) { double until = meter.Seconds + s; while (meter.Seconds < until && !done.Task.Wait(100)) Report(); if (done.Task.IsCompleted) done.Task.GetAwaiter().GetResult(); }
            }
            while (Task.WaitAny(new Task[] { done.Task }, 200) < 0) Report();
            var (bytes, _) = done.Task.GetAwaiter().GetResult();
            Report();
            return new TransferResult(bytes, meter.Seconds, Array.Empty<string>());
        }
        finally
        {
            stop.Cancel(); foreach (var w in workers) w.Join(5000);
            ch.Dispose();
        }
    }
}
