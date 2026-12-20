using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;

namespace LanLink {
  public static class RemoteAudio {
    [StructLayout(LayoutKind.Sequential, Pack = 2)]
    struct WaveFormat {
      public ushort Tag, Channels;
      public uint Rate, BytesPerSecond;
      public ushort Alignment, Bits, Extra;
    }

    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
    class EndpointEnumerator { }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IEndpoints {
      void EnumEndpoints(int flow, uint mask, out ICollection devices);
      void GetDefaultAudioEndpoint(int flow, int role, out IEndpoint endpoint);
      void GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IEndpoint endpoint);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IEndpoint {
      void Activate(ref Guid iid, uint context, IntPtr parameters, [MarshalAs(UnmanagedType.IUnknown)] out object instance);
      void OpenPropertyStore(uint access, out IProperties store);
      void GetId([MarshalAs(UnmanagedType.LPWStr)] out string id);
    }
    [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface ICollection {
      void GetCount(out uint count);
      void Item(uint index, out IEndpoint device);
    }
    [ComImport, Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IProperties {
      void GetCount(out uint count);
      void GetAt(uint index, out PropertyKey key);
      void GetValue(ref PropertyKey key, out PropVariant value);
    }
    [StructLayout(LayoutKind.Sequential, Pack=4)]
    struct PropertyKey { public Guid Id; public uint Index; }
    [StructLayout(LayoutKind.Explicit, Size=24)]
    struct PropVariant {
      [FieldOffset(0)] public ushort Type;
      [FieldOffset(8)] public IntPtr Pointer;
    }
    [DllImport("ole32.dll")] static extern int PropVariantClear(ref PropVariant value);

    [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioClient {
      void Initialize(int mode, uint flags, long duration, long periodicity, ref WaveFormat format, IntPtr session);
      void GetBufferSize(out uint frames);
      void GetStreamLatency(out long latency);
      void GetCurrentPadding(out uint frames);
      void IsFormatSupported(int mode, ref WaveFormat format, out IntPtr closest);
      void GetMixFormat(out IntPtr format);
      void GetDevicePeriod(out long defaultPeriod, out long minimum);
      void Start();
      void Stop();
      void Reset();
      void SetEventHandle(IntPtr handle);
      void GetService(ref Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object instance);
    }

    [ComImport, Guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface ICapture {
      void GetBuffer(out IntPtr data, out uint frames, out uint flags, out ulong position, out ulong timestamp);
      void ReleaseBuffer(uint frames);
      void GetNextPacketSize(out uint frames);
    }

    [ComImport, Guid("F294ACFC-3146-4483-A7BF-ADDCA7C260E2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IRender {
      void GetBuffer(uint frames, out IntPtr data);
      void ReleaseBuffer(uint frames, uint flags);
    }

    // Match only the driver's endpoint property, never localized or renamed speakers.
    static string Role(IEndpoint device) {
      IProperties props;
      device.OpenPropertyStore(0, out props);
      var key = new PropertyKey { Id=new Guid("80939edb-b971-4d15-b843-9c6b8aec0811"), Index=2 };
      PropVariant value;
      props.GetValue(ref key, out value);
      try { return value.Type == 31 ? Marshal.PtrToStringUni(value.Pointer) : null; }
      finally { PropVariantClear(ref value); }
    }

    static IEndpoint Find(IEndpoints devices, int flow, string role) {
      ICollection list;
      devices.EnumEndpoints(flow, 1, out list);
      uint count;
      list.GetCount(out count);
      IEndpoint match = null;
      for (uint i=0; i<count; ++i) {
        try {
          IEndpoint device;
          list.Item(i,out device);
          if (Role(device) != role) continue;
          if (match != null) return null; // Ambiguous installation.
          match = device;
        } catch (COMException) { } // Disconnected during enumeration.
      }
      return match;
    }

    static IEndpoint Feed(IEndpoints devices) {
      return Find(devices,1,"LanLink.Microphone") == null ? null : Find(devices,0,"LanLink.Feed");
    }

    public static bool HasVirtualMicrophone() {
      return Feed((IEndpoints)new EndpointEnumerator()) != null;
    }

    [ComImport, Guid("5CDF2C82-841E-4546-9722-0CF74078229A"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IEndpointVolume {
      void RegisterControlChangeNotify(IntPtr cb);
      void UnregisterControlChangeNotify(IntPtr cb);
      void GetChannelCount(out uint count);
      void SetMasterVolumeLevel(float value, IntPtr context);
      void SetMasterVolumeLevelScalar(float value, IntPtr context);
      void GetMasterVolumeLevel(out float value);
      void GetMasterVolumeLevelScalar(out float value);
      void SetChannelVolumeLevel(uint ch, float value, IntPtr context);
      void SetChannelVolumeLevelScalar(uint ch, float value, IntPtr context);
      void GetChannelVolumeLevel(uint ch, out float value);
      void GetChannelVolumeLevelScalar(uint ch, out float value);
      void SetMute([MarshalAs(UnmanagedType.Bool)] bool muted, IntPtr context);
      void GetMute([MarshalAs(UnmanagedType.Bool)] out bool muted);
    }

    // The child receives a lease only after the destination has started playing.
    // EOF from the service (including a crash) releases the original endpoint.
    public static void MuteWhileConnected() {
      var input = Console.OpenStandardInput();
      var output = Console.OpenStandardOutput();
      output.WriteByte(1); output.Flush();
      if (input.ReadByte() != 1) return;
      var devices = (IEndpoints)new EndpointEnumerator();
      IEndpoint device;
      devices.GetDefaultAudioEndpoint(0,0,out device);
      var iid = typeof(IEndpointVolume).GUID;
      object instance;
      device.Activate(ref iid,23,IntPtr.Zero,out instance);
      var volume = (IEndpointVolume)instance;
      bool muted;
      volume.GetMute(out muted);
      if (!muted) volume.SetMute(true,IntPtr.Zero);
      try {
        output.WriteByte(2); output.Flush();
        string currentId;
        device.GetId(out currentId);
        while (input.ReadByte() >= 0) {
          IEndpoint next;
          devices.GetDefaultAudioEndpoint(0,0,out next);
          string nextId;
          next.GetId(out nextId);
          Marshal.ReleaseComObject(next);
          if (currentId != nextId) { output.WriteByte(3); output.Flush(); return; }
        }
      } finally {
        if (!muted) volume.SetMute(false,IntPtr.Zero);
      }
    }

    [ComImport, Guid("72A22D78-CDE4-431D-B8CC-843A71199B6D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IActivation {
      void GetActivateResult(out int result, [MarshalAs(UnmanagedType.IUnknown)] out object instance);
    }

    [ComVisible(true), Guid("41D949AB-9862-444A-80F6-C261334DA5EB"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ICompletion {
      [PreserveSig] int ActivateCompleted(IActivation operation);
    }

    // ActivateAudioInterfaceAsync calls completion on a system worker thread.
    [ComVisible(true), Guid("94EA2B94-E9CC-49E0-C0FF-EE64CA8F5B90"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IAgileObject { }

    [ComVisible(true), ClassInterface(ClassInterfaceType.None)]
    public sealed class Completion : ICompletion, IAgileObject {
      internal readonly ManualResetEvent Ready = new ManualResetEvent(false);
      internal object Client;
      public int ActivateCompleted(IActivation operation) {
        try {
          int result;
          object value;
          operation.GetActivateResult(out result,out value);
          if (result >= 0) Client=value;
        } catch (COMException) { }
        finally { Ready.Set(); }
        return 0;
      }
    }

    [StructLayout(LayoutKind.Sequential)]
    struct BlobVariant {
      public long Type;
      public int Size;
      public IntPtr Bytes;
    }
    [DllImport("Mmdevapi.dll", CharSet=CharSet.Unicode, ExactSpelling=true)]
    static extern int ActivateAudioInterfaceAsync(string device, ref Guid iid, ref BlobVariant args,
        ICompletion callback, out IActivation operation);

    // Process loopback captures before endpoint mute. Exclude only the silent
    // capture helper's own tree. Older systems fall back to endpoint loopback.
    static IAudioClient ProcessLoopback(ref WaveFormat format) {
      var done = new Completion();
      var variant = new BlobVariant {Type=65, Size=12, Bytes=Marshal.AllocCoTaskMem(12)};
      try {
        Marshal.Copy(new int[]{1,System.Diagnostics.Process.GetCurrentProcess().Id,1},0,variant.Bytes,3);
        var iid=typeof(IAudioClient).GUID;
        IActivation operation;
        if (ActivateAudioInterfaceAsync(@"VAD\Process_Loopback",ref iid,ref variant,done,out operation)<0) return null;
        if (!done.Ready.WaitOne(2500) || done.Client==null) return null;
        var client=(IAudioClient)done.Client;
        client.Initialize(0,0x80020000U,800000,0,ref format,IntPtr.Zero);
        GC.KeepAlive(operation);
        return client;
      } catch (COMException) { return null; }
        catch (EntryPointNotFoundException) { return null; }
      finally { Marshal.FreeCoTaskMem(variant.Bytes); }
    }

    public static void Run(bool capture, bool microphone) {
      var enumerator = (IEndpoints)new EndpointEnumerator();
      IEndpoint endpoint;
      if (!capture && microphone) {
        endpoint = Feed(enumerator);
        if (endpoint == null) throw new InvalidOperationException("LanLink Virtual Microphone unavailable");
      } else {
        enumerator.GetDefaultAudioEndpoint(microphone ? 1 : 0, 0, out endpoint);
        if (Role(endpoint) != null) throw new InvalidOperationException("Select a physical device as the system default");
      }
      object instance;
      var iid = typeof(IAudioClient).GUID;
      endpoint.Activate(ref iid, 23, IntPtr.Zero, out instance);
      var client = (IAudioClient)instance;
      var format = new WaveFormat {Tag=1,Channels=2,Rate=48000,BytesPerSecond=192000,Alignment=4,Bits=16};
      if (capture && !microphone) {
        var loopback = ProcessLoopback(ref format);
        if (loopback != null) { Capture(loopback); return; }
      }
      const uint convert = 0x88000000;
      client.Initialize(0, convert | (capture && !microphone ? 0x20000U : 0U), microphone ? 400000 : 800000, 0, ref format, IntPtr.Zero);
      if (capture) Capture(client); else Play(client, enumerator, microphone ? null : endpoint);
    }

    static void Capture(IAudioClient client) {
      object instance;
      var iid = typeof(ICapture).GUID;
      client.GetService(ref iid, out instance);
      var capture = (ICapture)instance;
      var output = Console.OpenStandardOutput();
      var buffer = new byte[3840];
      client.Start();
      for (;;) {
        uint size;
        capture.GetNextPacketSize(out size);
        if (size == 0) { Thread.Sleep(4); continue; }
        IntPtr pointer;
        uint frames, flags;
        ulong position, timestamp;
        capture.GetBuffer(out pointer, out frames, out flags, out position, out timestamp);
        try {
          int count = checked((int)frames * 4);
          if (count > buffer.Length) buffer = new byte[count];
          if ((flags & 2) == 0) Marshal.Copy(pointer, buffer, 0, count);
          else Array.Clear(buffer, 0, count);
        } finally { capture.ReleaseBuffer(frames); }
        output.Write(buffer, 0, checked((int)frames * 4));
      }
    }

    static void Play(IAudioClient client, IEndpoints devices, IEndpoint speaker) {
      object instance;
      var iid = typeof(IRender).GUID;
      client.GetService(ref iid, out instance);
      var render = (IRender)instance;
      uint capacity;
      client.GetBufferSize(out capacity);
      string outputId = null;
      if (speaker != null) speaker.GetId(out outputId);
      int checkOutput = 0;
      var input = Console.OpenStandardInput();
      var ready = Console.OpenStandardOutput();
      ready.WriteByte(1);
      ready.Flush();
      var buffer = new byte[3840];
      bool started = false;
      for (;;) {
        int offset = 0;
        while (offset < buffer.Length) {
          int read = input.Read(buffer, offset, buffer.Length - offset);
          if (read == 0) { if (started) client.Stop(); return; }
          offset += read;
        }
        uint left = 960;
        offset = 0;
        while (left > 0) {
          uint occupied;
          client.GetCurrentPadding(out occupied);
          uint frames = Math.Min(left, capacity - occupied);
          if (frames == 0) { Thread.Sleep(3); continue; }
          IntPtr pointer;
          render.GetBuffer(frames, out pointer);
          int bytes = (int)frames * 4;
          Marshal.Copy(buffer, offset, pointer, bytes);
          render.ReleaseBuffer(frames, 0);
          offset += bytes;
          left -= frames;
          if (!started) { client.Start(); started = true; }
        }
        if (speaker == null) continue;
        // Let the service pace against WASAPI, not a successful pipe write.
        // Reopen on the new default instead of silently feeding the old device.
        if (++checkOutput == 25) {
          checkOutput = 0;
          IEndpoint current;
          devices.GetDefaultAudioEndpoint(0, 0, out current);
          try {
            string id;
            current.GetId(out id);
            if (id != outputId) { client.Stop(); return; }
          } finally { Marshal.ReleaseComObject(current); }
        }
        ready.WriteByte(2);
        ready.Flush();
      }
    }
  }
}
