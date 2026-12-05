/** Permission must be requested synchronously by the caller's click handler. No microphone fallback. */
export function requestDesktop(height: 720 | 1080 = 1080, surface: 'monitor' | 'browser' = 'monitor', audio = true): Promise<MediaStream> {
    return navigator.mediaDevices.getDisplayMedia({
        video: { displaySurface: surface, width: { max: 1920, ideal: height === 1080 ? 1920 : 1280 }, height: { max: 1080, ideal: height }, frameRate: { max: 30, ideal: 30 } },
        audio: audio ? { echoCancellation: false, noiseSuppression: false, autoGainControl: false, channelCount: { ideal: 2 } } : false,
        systemAudio: audio ? 'include' : 'exclude', selfBrowserSurface: 'exclude', surfaceSwitching: 'exclude',
    } as DisplayMediaStreamOptions);
}
export function requireVideo(stream: MediaStream): MediaStream {
    if (!stream.getVideoTracks().some(t => t.readyState === 'live')) {
        stopCapture(stream);
        throw new Error('没有取得画面，请重新选择要分享的内容。');
    }
    return stream;
}
export function stopCapture(stream?: MediaStream): void { stream?.getTracks().forEach(track => track.stop()); }
