export interface NativePlayerBridgeApi {
  prepare: (
    seq: number,
    url: string,
    cacheKey: string,
    title: string,
    artist: string,
    coverUrl: string,
  ) => void;
  play: (seq: number) => void;
  pause: () => void;
  stop: (seq: number) => void;
  seek: (positionMs: number) => void;
  setVolume: (volume: number) => void;
  setNext: (
    nextSeq: number,
    url: string,
    cacheKey: string,
    title: string,
    artist: string,
    coverUrl: string,
  ) => void;
  clearNext: () => void;
  setRepeatOne: (enabled: boolean) => void;
  updateMetadata: (title: string, artist: string, coverUrl: string) => void;
  evictCache: (cacheKey: string) => void;
}

export interface NativePlayerEventPayload {
  type: 'ready' | 'durationchange' | 'timeupdate' | 'play' | 'pause' | 'ended' | 'error' | 'trackchange';
  seq: number;
  currentTime?: number;
  duration?: number;
  code?: number;
  message?: string;
  ready?: boolean;
}

export interface NativeTrackContext {
  cacheKey?: string;
  title?: string;
  artist?: string;
  coverUrl?: string;
}

export interface NativeTrackChangeDetail {
  seq: number;
  url: string;
  cacheKey: string;
}

declare global {
  interface Window {
    AndroidNativePlayer?: NativePlayerBridgeApi;
    __onNativePlayerEvent?: (payload: NativePlayerEventPayload) => void;
  }
}

export function isNativePlayerAvailable(): boolean {
  return typeof window !== 'undefined' && Boolean(window.AndroidNativePlayer);
}

/**
 * 模拟 PlayerContext 所依赖的 HTMLAudioElement 子集，
 * 将所有实际播放/缓冲/缓存/音频焦点/通知栏控制委托给 Android Media3 ExoPlayer。
 */
export class NativeAudioElement extends EventTarget {
  private _idCounter = 0;
  private _activeId = 0;
  private _preparedSeq = -1;
  private _src = '';
  private _activeCacheKey = '';
  private _currentTime = 0;
  private _duration = Number.NaN;
  private _volume = 1;
  private _paused = true;
  private _ended = false;
  private _readyState = 0;
  private _error: { code: number; message?: string } | null = null;
  private _meta: { cacheKey: string; title: string; artist: string; coverUrl: string } = {
    cacheKey: '',
    title: '',
    artist: '',
    coverUrl: '',
  };
  private _nextInfo: { seq: number; url: string; cacheKey: string } | null = null;

  constructor() {
    super();
    if (typeof window !== 'undefined') {
      window.__onNativePlayerEvent = (payload: NativePlayerEventPayload) => {
        this.handleNativeEvent(payload);
      };
    }
  }

  private get bridge(): NativePlayerBridgeApi | undefined {
    return typeof window !== 'undefined' ? window.AndroidNativePlayer : undefined;
  }

  get src(): string {
    return this._src;
  }

  set src(val: string) {
    const nextUrl = val || '';
    if (!nextUrl) {
      this.resetSource();
      return;
    }

    const newSeq = ++this._idCounter;
    this._activeId = newSeq;
    this._preparedSeq = newSeq;
    this._src = nextUrl;
    this._activeCacheKey = this._meta.cacheKey;
    this._currentTime = 0;
    this._duration = Number.NaN;
    this._readyState = 0;
    this._ended = false;
    this._error = null;
    this._nextInfo = null;

    this.bridge?.prepare(
      newSeq,
      nextUrl,
      this._activeCacheKey,
      this._meta.title,
      this._meta.artist,
      this._meta.coverUrl,
    );
  }

  get currentSrc(): string {
    return this._src;
  }

  get currentTime(): number {
    return this._currentTime;
  }

  set currentTime(sec: number) {
    const safeSec = Number.isFinite(sec) ? Math.max(0, sec) : 0;
    this._currentTime = safeSec;
    if (this._src) {
      this.bridge?.seek(safeSec * 1000);
    }
  }

  get duration(): number {
    return this._duration;
  }

  get volume(): number {
    return this._volume;
  }

  set volume(v: number) {
    const safeVol = Number.isFinite(v) ? Math.max(0, Math.min(1, v)) : 1;
    this._volume = safeVol;
    this.bridge?.setVolume(safeVol);
  }

  get paused(): boolean {
    return this._paused;
  }

  get ended(): boolean {
    return this._ended;
  }

  get readyState(): number {
    return this._readyState;
  }

  get error(): { code: number; message?: string } | null {
    return this._error;
  }

  removeAttribute(name: string): void {
    if (name === 'src') {
      this.resetSource();
    }
  }

  load(): void {
    if (this._src && this._preparedSeq !== this._activeId) {
      this._preparedSeq = this._activeId;
      this.bridge?.prepare(
        this._activeId,
        this._src,
        this._activeCacheKey,
        this._meta.title,
        this._meta.artist,
        this._meta.coverUrl,
      );
    }
  }

  play(): Promise<void> {
    if (!this._src || this._activeId <= 0) {
      return Promise.reject(new Error('No audio source'));
    }
    this._paused = false;
    this._ended = false;
    this.bridge?.play(this._activeId);
    return Promise.resolve();
  }

  pause(): void {
    this._paused = true;
    this.bridge?.pause();
  }

  /** 在赋值 audio.src 之前调用，将稳定缓存键与通知栏初始元数据一并传递给原生 prepare */
  setTrackContext(ctx: NativeTrackContext): void {
    this._meta = {
      cacheKey: ctx.cacheKey || '',
      title: ctx.title || '',
      artist: ctx.artist || '',
      coverUrl: ctx.coverUrl || '',
    };
  }

  /** 驱逐当前曲目对应的磁盘缓存（用于 30s 试听片段或加载超时坏流） */
  evictCurrentCache(): void {
    const key = this._activeCacheKey || this._meta.cacheKey;
    if (key) {
      this.bridge?.evictCache(key);
    }
  }

  /** 预载下一首到 ExoPlayer 原生播放队列槽位 1，绝不覆盖当前 _activeId */
  setNextTrack(params: {
    url: string;
    cacheKey?: string;
    title?: string;
    artist?: string;
    coverUrl?: string;
  }): number {
    if (!params.url) {
      this.clearNextTrack();
      return 0;
    }
    const nextSeq = ++this._idCounter;
    const cacheKey = params.cacheKey || '';
    this._nextInfo = {
      seq: nextSeq,
      url: params.url,
      cacheKey,
    };
    this.bridge?.setNext(
      nextSeq,
      params.url,
      cacheKey,
      params.title || '',
      params.artist || '',
      params.coverUrl || '',
    );
    return nextSeq;
  }

  clearNextTrack(): void {
    this._nextInfo = null;
    this.bridge?.clearNext();
  }

  setRepeatOne(enabled: boolean): void {
    if (enabled) {
      this._nextInfo = null;
    }
    this.bridge?.setRepeatOne(enabled);
  }

  private resetSource(): void {
    const newSeq = ++this._idCounter;
    this._activeId = newSeq;
    this._preparedSeq = newSeq;
    this._src = '';
    this._activeCacheKey = '';
    this._currentTime = 0;
    this._duration = Number.NaN;
    this._readyState = 0;
    this._paused = true;
    this._ended = false;
    this._error = null;
    this._nextInfo = null;
    this.bridge?.stop(newSeq);
  }

  private handleNativeEvent(payload: NativePlayerEventPayload): void {
    if (!payload || typeof payload.type !== 'string') return;

    if (payload.type === 'trackchange') {
      const matchedNext = this._nextInfo && payload.seq === this._nextInfo.seq;
      if (matchedNext || payload.seq !== this._activeId) {
        const adoptedUrl = this._nextInfo?.url || this._src;
        const adoptedCacheKey = this._nextInfo?.cacheKey || '';
        this._activeId = payload.seq;
        this._preparedSeq = payload.seq;
        this._src = adoptedUrl;
        this._activeCacheKey = adoptedCacheKey;
        this._nextInfo = null;
        this._currentTime = typeof payload.currentTime === 'number' ? payload.currentTime : 0;
        this._duration =
          typeof payload.duration === 'number' && payload.duration > 0 ? payload.duration : Number.NaN;
        this._readyState = payload.ready ? 4 : 1;
        this._paused = false;
        this._ended = false;
        this._error = null;

        this.dispatchEvent(
          new CustomEvent<NativeTrackChangeDetail>('nativetrackchange', {
            detail: {
              seq: payload.seq,
              url: adoptedUrl,
              cacheKey: adoptedCacheKey,
            },
          }),
        );
        if (Number.isFinite(this._duration) && this._duration > 0) {
          this.dispatchEvent(new Event('durationchange'));
        }
      }
      return;
    }

    // 严格校验会话序号，丢弃过期曲目的异步事件
    if (payload.seq !== this._activeId) return;

    switch (payload.type) {
      case 'ready': {
        const wasReady = this._readyState >= 3;
        this._readyState = 4;
        if (typeof payload.currentTime === 'number' && Number.isFinite(payload.currentTime)) {
          this._currentTime = payload.currentTime;
        }
        if (typeof payload.duration === 'number' && payload.duration > 0) {
          this._duration = payload.duration;
          this.dispatchEvent(new Event('loadedmetadata'));
          this.dispatchEvent(new Event('durationchange'));
        }
        if (!wasReady) {
          this.dispatchEvent(new Event('loadeddata'));
          this.dispatchEvent(new Event('canplay'));
        }
        break;
      }
      case 'durationchange': {
        if (typeof payload.duration === 'number' && payload.duration > 0 && payload.duration !== this._duration) {
          this._duration = payload.duration;
          this.dispatchEvent(new Event('durationchange'));
        }
        break;
      }
      case 'timeupdate': {
        if (typeof payload.currentTime === 'number' && Number.isFinite(payload.currentTime)) {
          this._currentTime = payload.currentTime;
        }
        if (typeof payload.duration === 'number' && payload.duration > 0 && payload.duration !== this._duration) {
          this._duration = payload.duration;
          this.dispatchEvent(new Event('durationchange'));
        }
        this.dispatchEvent(new Event('timeupdate'));
        break;
      }
      case 'play': {
        this._paused = false;
        this._ended = false;
        this.dispatchEvent(new Event('play'));
        break;
      }
      case 'pause': {
        this._paused = true;
        this.dispatchEvent(new Event('pause'));
        break;
      }
      case 'ended': {
        this._paused = true;
        this._ended = true;
        this.dispatchEvent(new Event('pause'));
        this.dispatchEvent(new Event('ended'));
        break;
      }
      case 'error': {
        this._error = {
          code: typeof payload.code === 'number' ? payload.code : 4,
          message: payload.message || 'Playback error',
        };
        this._paused = true;
        this.dispatchEvent(new Event('error'));
        break;
      }
    }
  }
}

let singletonInstance: NativeAudioElement | null = null;

export function getNativeAudioElement(): NativeAudioElement {
  if (!singletonInstance) {
    singletonInstance = new NativeAudioElement();
  }
  return singletonInstance;
}
