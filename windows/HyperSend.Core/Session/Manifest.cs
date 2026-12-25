using System.Security.Cryptography;

namespace HyperSend.Core.Session;

public sealed record ManifestEntry(string Path, long Size);

public readonly record struct Segment(int File, long FileOffset, int ChunkOffset, int Length);

/// <summary>
/// Treats all files as one continuous byte range cut into equal chunks, so thousands
/// of small files share chunks and cost no extra round trips.
/// </summary>
public sealed class Layout
{
    private readonly long[] _start;
    public IReadOnlyList<ManifestEntry> Files { get; }
    public long TotalBytes { get; }
    public int ChunkSize { get; }
    public int ChunkCount { get; }

    public Layout(IReadOnlyList<ManifestEntry> files, int chunkSize)
    {
        if (chunkSize < 64 * 1024 || chunkSize > 8 * 1024 * 1024) throw new TransferException("Unsupported chunk size");
        Files = files; ChunkSize = chunkSize; _start = new long[files.Count];
        long t = 0;
        for (int i = 0; i < files.Count; i++)
        {
            if (files[i].Size < 0) throw new TransferException("Invalid file size");
            _start[i] = t; t = checked(t + files[i].Size);
        }
        TotalBytes = t;
        ChunkCount = checked((int)((t + chunkSize - 1) / chunkSize));
    }

    public int ChunkLength(int i) => (int)Math.Min(ChunkSize, TotalBytes - (long)i * ChunkSize);

    public IEnumerable<Segment> Segments(int chunk)
    {
        long pos = (long)chunk * ChunkSize, end = pos + ChunkLength(chunk), begin = pos;
        int f = Array.BinarySearch(_start, pos);
        if (f < 0) f = ~f - 1;
        else while (f > 0 && _start[f - 1] == pos) f--;
        while (pos < end)
        {
            long inFile = pos - _start[f];
            int n = (int)Math.Min(end - pos, Files[f].Size - inFile);
            if (n > 0) { yield return new Segment(f, inFile, (int)(pos - begin), n); pos += n; }
            f++;
        }
    }
}

/// <summary>Thread-safe set of finished chunks.</summary>
public sealed class ChunkMap
{
    private readonly byte[] _bits; private readonly object _l = new();
    public int Total { get; }
    public int Count { get; private set; }
    public ChunkMap(int total, byte[]? bits = null)
    {
        Total = total; _bits = new byte[(total + 7) / 8];
        if (bits == null) return;
        if (bits.Length != _bits.Length) throw new TransferException("Resume data does not match");
        for (int i = 0; i < total; i++) if ((bits[i >> 3] & (1 << (i & 7))) != 0) Set(i);
    }
    public bool Set(int i)
    {
        lock (_l)
        {
            int m = 1 << (i & 7);
            if ((_bits[i >> 3] & m) != 0) return false;
            _bits[i >> 3] |= (byte)m; Count++; return true;
        }
    }
    public bool Has(int i) { lock (_l) return (_bits[i >> 3] & (1 << (i & 7))) != 0; }
    public bool Full { get { lock (_l) return Count == Total; } }
    public byte[] ToArray() { lock (_l) return (byte[])_bits.Clone(); }
}

public interface ITransferSource : IDisposable
{
    IReadOnlyList<ManifestEntry> Files { get; }
    byte[] TransferId { get; }
    void Read(int file, long offset, Span<byte> dest);
}

/// <summary>Files and folders on disk.</summary>
public sealed class DiskSource : ITransferSource
{
    private readonly List<string> _paths = new(); private readonly List<ManifestEntry> _files = new();
    private readonly Dictionary<int, FileStream> _open = new(); private readonly LinkedList<int> _order = new();
    private readonly object _l = new();
    public IReadOnlyList<ManifestEntry> Files => _files;
    public byte[] TransferId { get; }

    public DiskSource(IEnumerable<string> paths)
    {
        var id = new WireWriter();
        void Add(string full, string rel)
        {
            var fi = new FileInfo(full);
            _paths.Add(full); _files.Add(new ManifestEntry(rel, fi.Length));
            id.Str(rel).I64(fi.Length).I64(fi.LastWriteTimeUtc.Ticks);
        }
        foreach (var p in paths)
        {
            if (Directory.Exists(p))
            {
                var root = new DirectoryInfo(p).FullName.TrimEnd('\\', '/');
                var name = Path.GetFileName(root);
                if (string.IsNullOrEmpty(name)) name = "Drive";
                var opt = new EnumerationOptions { RecurseSubdirectories = true, AttributesToSkip = FileAttributes.ReparsePoint };
                foreach (var f in Directory.EnumerateFiles(root, "*", opt).OrderBy(x => x, StringComparer.Ordinal))
                    Add(f, name + "/" + Path.GetRelativePath(root, f).Replace('\\', '/'));
            }
            else if (File.Exists(p)) Add(p, Path.GetFileName(p));
            else throw new TransferException($"File not found: {p}");
        }
        if (_files.Count == 0) throw new TransferException("There are no files to send");
        TransferId = SHA256.HashData(id.ToArray())[..16];
    }

    public void Read(int file, long offset, Span<byte> dest)
    {
        // Leases keep a handle from being closed while another stream reads it.
        FileStream fs;
        lock (_l)
        {
            if (!_open.TryGetValue(file, out fs!))
            {
                fs = new FileStream(_paths[file], FileMode.Open, FileAccess.Read, FileShare.Read, 1, FileOptions.None);
                _open[file] = fs; _order.AddLast(file);
                // Far more than the 16 streams can be using, so the oldest is idle.
                if (_open.Count > 256) { int old = _order.First!.Value; _order.RemoveFirst(); _open.Remove(old, out var o); _retired.Enqueue(o!); }
                if (_retired.Count > 64) _retired.Dequeue().Dispose();
            }
        }
        while (dest.Length > 0)
        {
            int n = RandomAccess.Read(fs.SafeFileHandle, dest, offset);
            if (n == 0) throw new TransferException($"{_files[file].Path} changed while it was being sent");
            dest = dest[n..]; offset += n;
        }
    }
    private readonly Queue<FileStream> _retired = new();

    public void Dispose()
    {
        lock (_l) { foreach (var f in _open.Values.Concat(_retired)) f.Dispose(); _open.Clear(); _retired.Clear(); _order.Clear(); }
    }
}
