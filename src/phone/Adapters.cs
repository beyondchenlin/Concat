// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Runtime.InteropServices;

namespace BKCut.Phone;

internal static class Adapters {
    // GUID out parameters cannot be marshalled through IDispatch.Invoke.
    // Preserve the vtable order of INetworkConnection in netlistmgr.h.
    [ComImport, Guid("DCB00005-570F-4A9B-8D69-199FDBA5723B")]
    [InterfaceType(ComInterfaceType.InterfaceIsDual)]
    interface Connection {
        [return: MarshalAs(UnmanagedType.Interface)] object GetNetwork();
        [return: MarshalAs(UnmanagedType.VariantBool)] bool GetIsConnectedToInternet();
        [return: MarshalAs(UnmanagedType.VariantBool)] bool GetIsConnected();
        int GetConnectivity();
        Guid GetConnectionId();
        Guid GetAdapterId();
    }
    public static Guid Id(object connection) => ((Connection)connection).GetAdapterId();
}
