namespace HyperSend.Core.Session;

/// <summary>
/// Writes chunks into part files and only moves them to their real names once every byte
/// has arrived. Progress is saved so an interrupted transfer continues where it stopped.
/// </summary>
public sealed class IncomingStore : IDisposable
{
    private sealed class Slot { public FileStream? Stream; public long Left; public readonly object Lock = new(); }

    private readonly string _dest, _partDir; private readonly Layout _layout; private readonly Slot[] _slots;
    private readonly string[] _names; private readonly object _saveLock = new(); private long _lastSave = Environment.TickCount64;
    public ChunkMap Map { get; }
    public IReadOnlyList<string> SavedPaths { get; private set; } = Array.Empty<string>();

    public IncomingStore(string dest, Layout layout, byte[] transferId)
    {
        _dest = Path.GetFullPath(dest); _layout = layout;
        _names = layout.Files.Select(f => SafeNames.Clean(f.Path)).ToArray();
        string root = Path.Combine(_dest, ".incoming");
        Directory.CreateDirectory(_dest);
        var rootInfo = Directory.CreateDirectory(root);
        try { rootInfo.Attributes |= FileAttributes.Hidden; } catch { }
        RemoveStale(root);
        _partDir = Path.Combine(root, Convert.ToHexString(transferId));
        Directory.CreateDirectory(_partDir);

        ChunkMap? map = null;
        try
        {
            var saved = Path.Combine(_partDir, "state");
            if (File.Exists(saved)) map = new ChunkMap(layout.ChunkCount, File.ReadAllBytes(saved));
        }
        catch { }
        // A part file that vanished cannot be resumed; a fully finished map means only the final move is left.
        if (map is { Full: false })
            for (int i = 0; i < _names.Length && map != null; i++)
                if (layout.Files[i].Size > 0 && !File.Exists(Part(i)) && Touched(i, map)) map = null;
        Map = map ?? new ChunkMap(layout.ChunkCount);

        long missing = 0;
        _slots = layout.Files.Select(_ => new Slot()).ToArray();
        for (int c = 0; c < layout.ChunkCount; c++)
            if (!Map.Has(c)) { missing += layout.ChunkLength(c); foreach (var s in layout.Segments(c)) _slots[s.File].Left += s.Length; }

        var drive = new DriveInfo(Path.GetPathRoot(_dest)!);
        if (drive.AvailableFreeSpace < missing + 100L * 1024 * 1024)
            throw new TransferException($"Not enough free space on {drive.Name}");
    }

    private string Part(int i) => Path.Combine(_partDir, i + ".part");

    private bool Touched(int file, ChunkMap map)
    {
        long start = 0; for (int i = 0; i < file; i++) start += _layout.Files[i].Size;
        long end = start + _layout.Files[file].Size - 1;
        for (int c = (int)(start / _layout.ChunkSize); c <= (int)(end / _layout.ChunkSize); c++) if (map.Has(c)) return true;
        return false;
    }

    public void Write(int chunk, ReadOnlySpan<byte> data)
    {
        foreach (var s in _layout.Segments(chunk).ToArray())
        {
            var slot = _slots[s.File]; FileStream fs;
            lock (slot.Lock)
            {
                if (slot.Stream == null)
                {
                    slot.Stream = new FileStream(Part(s.File), FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.Read, 1, FileOptions.None);
                    if (slot.Stream.Length != _layout.Files[s.File].Size) slot.Stream.SetLength(_layout.Files[s.File].Size);
                }
                fs = slot.Stream;
            }
            RandomAccess.Write(fs.SafeFileHandle, data.Slice(s.ChunkOffset, s.Length), s.FileOffset);
        }
    }

    /// <summary>Call once per chunk after Write. Closes files that need nothing more.</summary>
    public void Commit(int chunk)
    {
        foreach (var s in _layout.Segments(chunk).ToArray())
        {
            var slot = _slots[s.File];
            lock (slot.Lock) if ((slot.Left -= s.Length) == 0) { slot.Stream?.Dispose(); slot.Stream = null; }
        }
        if (Environment.TickCount64 - Interlocked.Read(ref _lastSave) > 1000) Save();
    }

    public void Save()
    {
        lock (_saveLock)
        {
            Interlocked.Exchange(ref _lastSave, Environment.TickCount64);
            var tmp = Path.Combine(_partDir, "state.tmp");
            File.WriteAllBytes(tmp, Map.ToArray());
            File.Move(tmp, Path.Combine(_partDir, "state"), true);
        }
    }

    public void Finish()
    {
        if (!Map.Full) throw new TransferException("Some data is missing");
        CloseAll(); Save();
        var roots = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase); var saved = new List<string>();
        for (int i = 0; i < _names.Length; i++)
        {
            var part = Part(i);
            if (!File.Exists(part))
            {
                if (_layout.Files[i].Size > 0) continue; // moved before an earlier interruption
                File.Create(part).Dispose();
            }
            int cut = _names[i].IndexOf('/'); string target;
            if (cut < 0) target = Unique(Path.Combine(_dest, _names[i]));
            else
            {
                string top = _names[i][..cut];
                if (!roots.TryGetValue(top, out var folder)) roots[top] = folder = Unique(Path.Combine(_dest, top));
                target = Unique(Path.Combine(folder, _names[i][(cut + 1)..].Replace('/', Path.DirectorySeparatorChar)));
                Directory.CreateDirectory(Path.GetDirectoryName(target)!);
            }
            if (!Path.GetFullPath(target).StartsWith(_dest.TrimEnd('\\', '/') + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
                throw new TransferException("Unsafe file name rejected");
            File.Move(part, target); saved.Add(target);
        }
        SavedPaths = saved;
        try { Directory.Delete(_partDir, true); } catch { }
    }

    private static string Unique(string p)
    {
        if (!File.Exists(p) && !Directory.Exists(p)) return p;
        string dir = Path.GetDirectoryName(p)!, stem = Path.GetFileNameWithoutExtension(p), ext = Path.GetExtension(p);
        for (int i = 1; ; i++) { var c = Path.Combine(dir, $"{stem} ({i}){ext}"); if (!File.Exists(c) && !Directory.Exists(c)) return c; }
    }

    private static void RemoveStale(string root)
    {
        foreach (var d in new DirectoryInfo(root).EnumerateDirectories())
            // Only folders this class made: 32 hex digits, untouched for a week.
            if (d.Name.Length == 32 && d.Name.All(Uri.IsHexDigit) && d.LastWriteTimeUtc < DateTime.UtcNow.AddDays(-7))
                try { d.Delete(true); } catch { }
    }

    private void CloseAll() { foreach (var s in _slots) lock (s.Lock) { s.Stream?.Dispose(); s.Stream = null; } }
    public void Dispose() { CloseAll(); if (!Map.Full && Map.Count > 0) try { Save(); } catch { } }
}

/// <summary>Turns names from another device into names that are valid here, without leaving the folder.</summary>
public static class SafeNames
{
    private static readonly HashSet<string> Reserved = new(StringComparer.OrdinalIgnoreCase)
    { "CON","PRN","AUX","NUL","COM1","COM2","COM3","COM4","COM5","COM6","COM7","COM8","COM9","LPT1","LPT2","LPT3","LPT4","LPT5","LPT6","LPT7","LPT8","LPT9" };

    public static string Clean(string path)
    {
        var parts = path.Replace('\\', '/').Split('/', StringSplitOptions.RemoveEmptyEntries).ToArray();
        if (parts.Length == 0 || parts.Length > 64) throw new TransferException("Unsafe file name rejected");
        for (int i = 0; i < parts.Length; i++)
        {
            if (parts[i] is "." or "..") throw new TransferException("Unsafe file name rejected");
            var s = new string(parts[i].Select(c => c < 32 || "<>:\"|?*".Contains(c) ? '_' : c).ToArray()).TrimEnd('.', ' ').TrimStart(' ');
            if (s.Length == 0) s = "_";
            if (Reserved.Contains(s.Split('.')[0].TrimEnd())) s = "_" + s;
            if (i == 0 && s.Equals(".incoming", StringComparison.OrdinalIgnoreCase)) s = "_incoming";
            parts[i] = s;
        }
        return string.Join('/', parts);
    }
}
