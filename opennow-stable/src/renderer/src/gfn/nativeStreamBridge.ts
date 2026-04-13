import type { StreamDiagnostics } from "./webrtcClient";
import type { IceCandidatePayload, IceServer } from "@shared/gfn";

type NativeStreamerEventType =
  | "localDescription"
  | "iceCandidate"
  | "iceConnectionState"
  | "connectionState"
  | "dataChannelState"
  | "dataChannelMessage"
  | "videoTrackReceived"
  | "audioTrackReceived"
  | "error"
  | "stats"
  | "touchEvent";

interface LocalDescriptionEvent {
  type: string;
  sdp: string;
}

interface IceCandidateEvent {
  candidate: string;
  sdpMid: string;
  sdpMLineIndex: number;
}

interface ConnectionStateEvent {
  state: string;
}

interface DataChannelStateEvent {
  label: string;
  open: boolean;
}

interface DataChannelMessageEvent {
  label: string;
  data: string;
}

interface StatsEvent {
  bitrateKbps: number;
  framesReceived: number;
  framesDecoded: number;
  framesDropped: number;
  packetsReceived: number;
  packetsLost: number;
  jitterMs: number;
  rttMs: number;
  codec: string;
  resolution: string;
  fps: number;
}

interface TouchEvent {
  type: "down" | "move" | "up" | "multitouch";
  pointerId?: number;
  x: number;
  y: number;
  dx?: number;
  dy?: number;
  touches?: Array<{ pointerId: number; x: number; y: number }>;
}

interface ErrorEvent {
  error: string;
}

function callCapacitor(plugin: string, method: string, args: object = {}): Promise<any> {
  return new Promise((resolve, reject) => {
    const cap = (window as any).Capacitor;
    if (!cap) {
      reject(new Error("Capacitor bridge not available"));
      return;
    }
    if (cap.nativePromise) {
      cap.nativePromise(plugin, method, args).then(resolve).catch(reject);
      return;
    }
    if (cap.Plugins?.[plugin]?.[method]) {
      cap.Plugins[plugin][method](args).then(resolve).catch(reject);
      return;
    }
    reject(new Error(`Plugin NativeStreamer.${method} not found on bridge`));
  });
}

function addCapacitorListener(
  plugin: string,
  eventName: string,
  callback: (data: any) => void
): () => void {
  const cap = (window as any).Capacitor;
  if (!cap) return () => {};

  if (cap.Plugins?.[plugin]?.addListener) {
    const handle = cap.Plugins[plugin].addListener(eventName, callback);
    return () => handle?.remove?.();
  }
  return () => {};
}

function base64ToUint8Array(base64: string): Uint8Array {
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function uint8ArrayToBase64(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary);
}

export interface NativeStreamBridgeCallbacks {
  onLog?: (line: string) => void;
  onStats?: (stats: StreamDiagnostics) => void;
  onLocalDescription?: (type: string, sdp: string) => void;
  onIceCandidate?: (candidate: IceCandidatePayload) => void;
  onConnectionStateChange?: (state: string) => void;
  onDataChannelOpen?: (label: string) => void;
  onDataChannelMessage?: (label: string, data: Uint8Array) => void;
  onTouchEvent?: (event: TouchEvent) => void;
  onVideoTrackReceived?: () => void;
  onError?: (error: string) => void;
}

export class NativeStreamBridge {
  private callbacks: NativeStreamBridgeCallbacks;
  private listenerRemovers: Array<() => void> = [];
  private isInitialized = false;
  private connectionState = "new";
  private inputChannelOpen = false;
  private mouseChannelOpen = false;

  private lastStats: StreamDiagnostics = this.defaultDiagnostics();

  constructor(callbacks: NativeStreamBridgeCallbacks = {}) {
    this.callbacks = callbacks;
  }

  private defaultDiagnostics(): StreamDiagnostics {
    return {
      connectionState: "new",
      inputReady: false,
      connectedGamepads: 0,
      resolution: "",
      codec: "",
      isHdr: false,
      bitrateKbps: 0,
      decodeFps: 0,
      renderFps: 0,
      packetsLost: 0,
      packetsReceived: 0,
      packetLossPercent: 0,
      jitterMs: 0,
      rttMs: 0,
      framesReceived: 0,
      framesDecoded: 0,
      framesDropped: 0,
      decodeTimeMs: 0,
      renderTimeMs: 0,
      jitterBufferDelayMs: 0,
      inputQueueBufferedBytes: 0,
      inputQueuePeakBufferedBytes: 0,
      inputQueueDropCount: 0,
      inputQueueMaxSchedulingDelayMs: 0,
      gpuType: "",
      serverRegion: "",
      micState: "uninitialized",
      micEnabled: false,
    };
  }

  async initialize(): Promise<void> {
    if (this.isInitialized) return;

    this.log("Initializing native streamer...");

    this.setupListeners();

    await callCapacitor("NativeStreamer", "initialize");
    this.isInitialized = true;

    this.log("Native streamer initialized");
  }

  private setupListeners(): void {
    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "localDescription", (event: LocalDescriptionEvent) => {
        this.log(`Local description: ${event.type}`);
        this.callbacks.onLocalDescription?.(event.type, event.sdp);
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "iceCandidate", (event: IceCandidateEvent) => {
        this.log(`ICE candidate: ${event.candidate.substring(0, 50)}...`);
        this.callbacks.onIceCandidate?.({
          candidate: event.candidate,
          sdpMid: event.sdpMid || null,
          sdpMLineIndex: event.sdpMLineIndex ?? null,
        });
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "iceConnectionState", (event: ConnectionStateEvent) => {
        this.log(`ICE connection state: ${event.state}`);
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "connectionState", (event: ConnectionStateEvent) => {
        this.log(`Connection state: ${event.state}`);
        this.connectionState = event.state;
        this.updateStats();
        this.callbacks.onConnectionStateChange?.(event.state);
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "dataChannelState", (event: DataChannelStateEvent) => {
        this.log(`Data channel ${event.label}: ${event.open ? "open" : "closed"}`);
        if (event.label === "input" || event.label === "inputChannel") {
          this.inputChannelOpen = event.open;
        }
        if (event.label === "mouse" || event.label === "mouseChannel") {
          this.mouseChannelOpen = event.open;
        }
        this.updateStats();
        if (event.open) {
          this.callbacks.onDataChannelOpen?.(event.label);
        }
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "dataChannelMessage", (event: DataChannelMessageEvent) => {
        const data = base64ToUint8Array(event.data);
        this.callbacks.onDataChannelMessage?.(event.label, data);
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "videoTrackReceived", () => {
        this.log("Video track received");
        this.callbacks.onVideoTrackReceived?.();
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "audioTrackReceived", () => {
        this.log("Audio track received");
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "error", (event: ErrorEvent) => {
        this.log(`Error: ${event.error}`);
        this.callbacks.onError?.(event.error);
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "stats", (event: StatsEvent) => {
        this.updateStatsFromNative(event);
      })
    );

    this.listenerRemovers.push(
      addCapacitorListener("NativeStreamer", "touchEvent", (event: TouchEvent) => {
        this.callbacks.onTouchEvent?.(event);
      })
    );
  }

  private updateStats(): void {
    this.lastStats = {
      ...this.lastStats,
      connectionState: this.connectionState as any,
      inputReady: this.inputChannelOpen || this.mouseChannelOpen,
    };
    this.callbacks.onStats?.(this.lastStats);
  }

  private updateStatsFromNative(event: StatsEvent): void {
    const lossPercent =
      event.packetsReceived > 0
        ? (event.packetsLost / (event.packetsReceived + event.packetsLost)) * 100
        : 0;

    this.lastStats = {
      ...this.lastStats,
      connectionState: this.connectionState as any,
      inputReady: this.inputChannelOpen || this.mouseChannelOpen,
      resolution: event.resolution,
      codec: event.codec,
      isHdr: event.codec.toLowerCase().includes("hevc") || event.codec.toLowerCase().includes("h265"),
      bitrateKbps: event.bitrateKbps,
      decodeFps: event.fps,
      renderFps: event.fps,
      packetsLost: event.packetsLost,
      packetsReceived: event.packetsReceived,
      packetLossPercent: lossPercent,
      jitterMs: event.jitterMs,
      rttMs: event.rttMs,
      framesReceived: event.framesReceived,
      framesDecoded: event.framesDecoded,
      framesDropped: event.framesDropped,
    };
    this.callbacks.onStats?.(this.lastStats);
  }

  async createPeerConnection(iceServers: IceServer[]): Promise<void> {
    if (!this.isInitialized) {
      throw new Error("Native streamer not initialized");
    }

    const nativeIceServers = iceServers.map((server) => ({
      urls: server.urls,
      username: server.username || null,
      credential: server.credential || null,
    }));

    await callCapacitor("NativeStreamer", "createPeerConnection", {
      iceServers: nativeIceServers,
    });

    this.log("PeerConnection created");
  }

  async setRemoteOffer(sdp: string): Promise<void> {
    if (!this.isInitialized) {
      throw new Error("Native streamer not initialized");
    }

    await callCapacitor("NativeStreamer", "setRemoteDescription", {
      type: "offer",
      sdp,
    });

    this.log("Remote offer set");
  }

  async addIceCandidate(candidate: IceCandidatePayload): Promise<void> {
    if (!this.isInitialized) {
      throw new Error("Native streamer not initialized");
    }

    await callCapacitor("NativeStreamer", "addIceCandidate", {
      candidate: candidate.candidate,
      sdpMid: candidate.sdpMid ?? null,
      sdpMLineIndex: candidate.sdpMLineIndex ?? null,
    });
  }

  sendInputData(data: Uint8Array): boolean {
    if (!this.inputChannelOpen) return false;

    const base64 = uint8ArrayToBase64(data);
    callCapacitor("NativeStreamer", "sendInputData", { data: base64 }).catch((e) => {
      this.log(`Failed to send input data: ${e.message}`);
    });
    return true;
  }

  sendMouseData(data: Uint8Array): boolean {
    if (!this.mouseChannelOpen && !this.inputChannelOpen) return false;

    const base64 = uint8ArrayToBase64(data);
    callCapacitor("NativeStreamer", "sendMouseData", { data: base64 }).catch((e) => {
      this.log(`Failed to send mouse data: ${e.message}`);
    });
    return true;
  }

  async showVideoView(): Promise<void> {
    await callCapacitor("NativeStreamer", "showVideoView");
    this.log("Video view shown");
  }

  async hideVideoView(): Promise<void> {
    await callCapacitor("NativeStreamer", "hideVideoView");
    this.log("Video view hidden");
  }

  async setVideoPosition(x: number, y: number, width: number, height: number): Promise<void> {
    await callCapacitor("NativeStreamer", "setVideoPosition", {
      x: Math.round(x),
      y: Math.round(y),
      width: Math.round(width),
      height: Math.round(height),
    });
  }

  async addMicrophoneTrack(): Promise<boolean> {
    const result = await callCapacitor("NativeStreamer", "addMicrophoneTrack");
    return result?.success ?? false;
  }

  async setMicrophoneEnabled(enabled: boolean): Promise<void> {
    await callCapacitor("NativeStreamer", "setMicrophoneEnabled", { enabled });
    this.lastStats = { ...this.lastStats, micEnabled: enabled };
  }

  async getStats(): Promise<StreamDiagnostics> {
    try {
      const result = await callCapacitor("NativeStreamer", "getStats");
      if (result) {
        this.updateStatsFromNative(result);
      }
    } catch {
    }
    return this.lastStats;
  }

  isStreaming(): boolean {
    return this.connectionState === "connected" || this.connectionState === "connecting";
  }

  isInputReady(): boolean {
    return this.inputChannelOpen || this.mouseChannelOpen;
  }

  async dispose(): Promise<void> {
    this.log("Disposing native streamer...");

    for (const remove of this.listenerRemovers) {
      try {
        remove();
      } catch {
      }
    }
    this.listenerRemovers = [];

    try {
      await callCapacitor("NativeStreamer", "dispose");
    } catch {
    }

    this.isInitialized = false;
    this.connectionState = "closed";
    this.inputChannelOpen = false;
    this.mouseChannelOpen = false;
    this.lastStats = this.defaultDiagnostics();

    this.log("Native streamer disposed");
  }

  private log(message: string): void {
    console.log(`[NativeStreamBridge] ${message}`);
    this.callbacks.onLog?.(`[NativeStreamBridge] ${message}`);
  }
}

export function isNativeStreamerAvailable(): boolean {
  const cap = (window as any).Capacitor;
  if (!cap) return false;

  if (cap.isPluginAvailable?.("NativeStreamer")) {
    return true;
  }

  if (cap.Plugins?.NativeStreamer) {
    return true;
  }

  return false;
}
