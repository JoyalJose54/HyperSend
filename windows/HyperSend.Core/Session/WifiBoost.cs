using System.Runtime.InteropServices;

namespace HyperSend.Core.Session;

/// <summary>
/// While held, asks Windows not to scan for other networks and to favour streaming, which avoids
/// speed dips during a transfer. Windows undoes both when the handle closes. No admin needed.
/// </summary>
public sealed class WifiBoost : IDisposable
{
    [DllImport("wlanapi")] private static extern int WlanOpenHandle(int ver, IntPtr r, out int neg, out IntPtr h);
    [DllImport("wlanapi")] private static extern int WlanCloseHandle(IntPtr h, IntPtr r);
    [DllImport("wlanapi")] private static extern int WlanEnumInterfaces(IntPtr h, IntPtr r, out IntPtr list);
    [DllImport("wlanapi")] private static extern int WlanSetInterface(IntPtr h, ref Guid g, int op, int size, ref int data, IntPtr r);
    [DllImport("wlanapi")] private static extern void WlanFreeMemory(IntPtr p);
    [DllImport("kernel32")] private static extern uint SetThreadExecutionState(uint f);
    private IntPtr _h; private readonly Timer? _awake;

    public WifiBoost()
    {
        if (!OperatingSystem.IsWindows()) return;
        _awake = new Timer(_ => SetThreadExecutionState(1), null, 0, 20000); // keep the PC from sleeping
        try
        {
            if (WlanOpenHandle(2, IntPtr.Zero, out _, out _h) != 0) { _h = IntPtr.Zero; return; }
            if (WlanEnumInterfaces(_h, IntPtr.Zero, out var list) != 0) return;
            int n = Marshal.ReadInt32(list);
            for (int i = 0; i < n; i++)
            {
                var g = Marshal.PtrToStructure<Guid>(list + 8 + i * 532); int off = 0, on = 1;
                WlanSetInterface(_h, ref g, 2, 4, ref off, IntPtr.Zero); // background scan
                WlanSetInterface(_h, ref g, 3, 4, ref on, IntPtr.Zero);  // media streaming mode
            }
            WlanFreeMemory(list);
        }
        catch (DllNotFoundException) { }
    }
    public void Dispose() { _awake?.Dispose(); if (_h != IntPtr.Zero) { WlanCloseHandle(_h, IntPtr.Zero); _h = IntPtr.Zero; } }
}
