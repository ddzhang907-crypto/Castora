"""Instance-scoped mirror controls for the pinned WebRTC revision.

No NetEq, congestion-control, retransmission or codec algorithms are replaced.
Exact anchors deliberately fail on upstream drift; rerunning is idempotent.
"""
from pathlib import Path


def apply(root: Path) -> None:
    files: dict[str, str] = {}

    def replace(name: str, old: str, new: str) -> None:
        source = files.get(name, (root / name).read_text())
        if new in source:
            return
        if source.count(old) != 1:
            raise RuntimeError(f"WebRTC mirror patch drift: {name}: {old[:100]!r}")
        files[name] = source.replace(old, new)

    def before(name: str, anchor: str, addition: str) -> None:
        replace(name, anchor, addition + anchor)

    # Return codes: -1 unavailable, 0 fast, 1 awaiting clocks,
    # 2 within 30ms estimated skew, 3 correction limited, 4 converging. Repeated calls query.
    receiver = 'api/rtp_receiver_interface.h'
    before(receiver, '  virtual void SetJitterBufferMinimumDelay(',
           '  virtual int SetReceiveSynchronization(bool enabled, int max_delay_ms) { return -1; }\n\n')
    before('pc/rtp_receiver_proxy.h', 'PROXY_SECONDARY_METHOD1(void,\n                        SetJitterBufferMinimumDelay,',
           'PROXY_SECONDARY_METHOD2(int, SetReceiveSynchronization, bool, int)\n')
    before('pc/video_rtp_receiver.h', '  void SetJitterBufferMinimumDelay(',
           '  int SetReceiveSynchronization(bool enabled, int max_delay_ms) override;\n')
    before('pc/video_rtp_receiver.h', '  JitterBufferDelay delay_',
           '  bool sync_enabled_ RTC_GUARDED_BY(network_thread_) = true;\n'
           '  int sync_max_delay_ms_ RTC_GUARDED_BY(network_thread_) = 10000;\n')
    before('pc/video_rtp_receiver.cc', 'void VideoRtpReceiver::SetJitterBufferMinimumDelay(', '''int VideoRtpReceiver::SetReceiveSynchronization(bool enabled, int max_delay_ms) {
  RTC_DCHECK_RUN_ON(network_thread_);
  sync_enabled_ = enabled;
  sync_max_delay_ms_ = max_delay_ms;
  auto* channel = video_media_channel();
  return channel && signaled_ssrc_
      ? channel->SetReceiveSynchronization(*signaled_ssrc_, enabled, max_delay_ms)
      : (enabled ? 1 : 0);
}

''')
    before('pc/video_rtp_receiver.cc', '    if (frame_decryptor_) {',
           '    video_channel->SetReceiveSynchronization(*signaled_ssrc_, sync_enabled_, sync_max_delay_ms_);\n')
    before('media/base/media_channel.h', 'class VideoMediaReceiveChannelInterface :', '')
    name = 'media/base/media_channel.h'
    # Restrict insertion to video rather than all MediaReceiveChannel instances.
    source = (root / name).read_text()
    pos = source.index('class VideoMediaReceiveChannelInterface :')
    anchor = source[pos:source.index(' public:', pos) + len(' public:')]
    replace(name, anchor, anchor + '\n  virtual int SetReceiveSynchronization(uint32_t ssrc, bool enabled, int max_delay_ms) { return -1; }')
    before('media/engine/webrtc_video_engine.h', '  bool SetBaseMinimumPlayoutDelayMs(uint32_t ssrc,',
           '  int SetReceiveSynchronization(uint32_t ssrc, bool enabled, int max_delay_ms) override;\n')
    before('media/engine/webrtc_video_engine.h', '    bool SetBaseMinimumPlayoutDelayMs(int delay_ms);',
           '    int SetReceiveSynchronization(bool enabled, int max_delay_ms);\n'
           '    bool sync_enabled_ = true;\n    int sync_max_delay_ms_ = 10000;\n')
    before('media/engine/webrtc_video_engine.cc', 'bool WebRtcVideoReceiveChannel::SetBaseMinimumPlayoutDelayMs(', '''int WebRtcVideoReceiveChannel::SetReceiveSynchronization(uint32_t ssrc, bool enabled, int max_delay_ms) {
  RTC_DCHECK_RUN_ON(&thread_checker_);
  auto stream = receive_streams_.find(ssrc);
  return stream == receive_streams_.end() ? -1 : stream->second->SetReceiveSynchronization(enabled, max_delay_ms);
}

int WebRtcVideoReceiveChannel::WebRtcVideoReceiveStream::SetReceiveSynchronization(bool enabled, int max_delay_ms) {
  sync_enabled_ = enabled;
  sync_max_delay_ms_ = max_delay_ms;
  return stream_ ? stream_->SetReceiveSynchronization(enabled, max_delay_ms) : (enabled ? 1 : 0);
}

''')
    replace('media/engine/webrtc_video_engine.cc', '  stream_ = call_->CreateVideoReceiveStream(std::move(config));',
            '  stream_ = call_->CreateVideoReceiveStream(std::move(config));\n  stream_->SetReceiveSynchronization(sync_enabled_, sync_max_delay_ms_);')
    before('call/video_receive_stream.h', '  virtual bool SetBaseMinimumPlayoutDelayMs(',
           '  virtual int SetReceiveSynchronization(bool enabled, int max_delay_ms) { return -1; }\n')
    before('video/video_receive_stream2.h', '  bool SetBaseMinimumPlayoutDelayMs(',
           '  int SetReceiveSynchronization(bool enabled, int max_delay_ms) override;\n')
    before('video/video_receive_stream2.cc', 'void VideoReceiveStream2::SetSync(', '''int VideoReceiveStream2::SetReceiveSynchronization(bool enabled, int max_delay_ms) {
  RTC_DCHECK_RUN_ON(&network_sequence_checker_);
  return rtp_stream_sync_.SetReceiveSynchronization(enabled, max_delay_ms);
}

''')
    before('video/rtp_streams_synchronizer2.h', '  void ConfigureSync(',
           '  int SetReceiveSynchronization(bool enabled, int max_delay_ms);\n')
    before('video/rtp_streams_synchronizer2.h', '  const Environment env_;',
           '  bool sync_enabled_ = true;\n  int max_sync_delay_ms_ = 10000;\n  int sync_state_ = 1;\n  int64_t sync_updated_ms_ = 0;\n')
    before('video/rtp_streams_synchronizer2.cc', 'void RtpStreamsSynchronizer::ConfigureSync(', '''int RtpStreamsSynchronizer::SetReceiveSynchronization(bool enabled, int max_delay_ms) {
  RTC_DCHECK_RUN_ON(network_queue_);
  if (max_delay_ms < 0 || max_delay_ms > 10000) return -1;
  if (sync_enabled_ != enabled || max_sync_delay_ms_ != max_delay_ms) {
    sync_enabled_ = enabled;
    max_sync_delay_ms_ = max_delay_ms;
    sync_state_ = enabled ? 1 : 0;
    sync_updated_ms_ = 0;
    syncable_video_->SetMinimumPlayoutDelay(TimeDelta::Zero());
    if (syncable_audio_) syncable_audio_->SetMinimumPlayoutDelay(TimeDelta::Zero());
    // Preserve the continuously refreshed RTP/NTP mapping; only reset correction history.
    if (sync_) sync_.reset(new StreamSynchronization(syncable_video_->id(), syncable_audio_->id()));
  }
  if (enabled && env_.clock().TimeInMilliseconds() - sync_updated_ms_ > 2500) {
    sync_state_ = 1;
    syncable_video_->SetMinimumPlayoutDelay(TimeDelta::Zero());
    if (syncable_audio_) syncable_audio_->SetMinimumPlayoutDelay(TimeDelta::Zero());
    if (sync_) sync_.reset(new StreamSynchronization(syncable_video_->id(), syncable_audio_->id()));
    return 1;
  }
  return sync_state_;
}

''')
    replace('video/rtp_streams_synchronizer2.cc', '  syncable_audio_ = syncable_audio;', '''  if (syncable_audio_) syncable_audio_->SetMinimumPlayoutDelay(TimeDelta::Zero());
  syncable_video_->SetMinimumPlayoutDelay(TimeDelta::Zero());
  sync_state_ = sync_enabled_ ? 1 : 0;
  sync_updated_ms_ = 0;
  std::destroy_at(&audio_measurement_); std::construct_at(&audio_measurement_);
  std::destroy_at(&video_measurement_); std::construct_at(&video_measurement_);
  syncable_audio_ = syncable_audio;
  if (!sync_enabled_ && syncable_audio_) syncable_audio_->SetMinimumPlayoutDelay(TimeDelta::Zero());''')
    replace('video/rtp_streams_synchronizer2.cc', '  if (!syncable_audio_)\n    return;',
            '  if (!syncable_audio_)\n    return;')
    before('video/rtp_streams_synchronizer2.cc', '  int target_audio_delay_ms = 0;', '''  if (!sync_enabled_) return;
  const int skew_ms = video_info->current_delay.ms() - audio_info->current_delay.ms() + relative_delay_ms;
  sync_state_ = std::abs(skew_ms) <= 30 ? 2 : 4;
  sync_updated_ms_ = now_ms;
''')
    before('video/rtp_streams_synchronizer2.cc', '  if (!syncable_audio_->SetMinimumPlayoutDelay(', '''  // Only cap sync-imposed minima. Natural NetEq/video jitter remains untouched.
  if (target_audio_delay_ms > max_sync_delay_ms_ || target_video_delay_ms > max_sync_delay_ms_) {
    sync_state_ = 3;
    if (target_audio_delay_ms > max_sync_delay_ms_) sync_->ReduceAudioDelay();
    if (target_video_delay_ms > max_sync_delay_ms_) sync_->ReduceVideoDelay();
  }
  target_audio_delay_ms = std::min(target_audio_delay_ms, max_sync_delay_ms_);
  target_video_delay_ms = std::min(target_video_delay_ms, max_sync_delay_ms_);
''')
    before('video/rtp_streams_synchronizer2.cc', '#include <cstdint>', '#include <algorithm>\n#include <cstdlib>\n')
    java = 'sdk/android/api/org/webrtc/RtpReceiver.java'
    before(java, '  @NativeMethods', '''  /** Per receiver: -1 unsupported, 0 fast, 1 awaiting clocks, 2 aligned, 3 limited, 4 converging. */
  public int setReceiveSynchronization(boolean enabled, int maxDelayMs) {
    return lifecycleLock.call(receiver -> RtpReceiverJni.get().setReceiveSynchronization(receiver, enabled, maxDelayMs));
  }

''')
    before(java, '    long getTrack(', '    int setReceiveSynchronization(long receiver, boolean enabled, int maxDelayMs);\n\n')
    before('sdk/android/src/jni/pc/rtp_receiver.cc', 'static jlong JNI_RtpReceiver_GetTrack(', '''static jint JNI_RtpReceiver_SetReceiveSynchronization(JNIEnv* env, jlong receiver, jboolean enabled, jint max_delay_ms) {
  return reinterpret_cast<RtpReceiverInterface*>(receiver)->SetReceiveSynchronization(enabled, max_delay_ms);
}

''')
    # An external PCM sink is called on the ADM producer worker, never Oboe's callback.
    adm = 'sdk/android/api/org/webrtc/audio/JavaAudioDeviceModule.java'
    before(adm, '  public static Builder builder(', '''  public interface PcmOutput {
    boolean open(int sampleRate, int channels);
    int write(java.nio.ByteBuffer pcm, int bytes);
    int delayMs();
    void close();
  }

''')
    before(adm, '    private boolean enableVolumeLogger;', '''    private PcmOutput pcmOutput;
    public Builder setPcmOutput(PcmOutput output) { pcmOutput = output; return this; }
''')
    before(adm, '      return new JavaAudioDeviceModule(context,', '      audioOutput.setPcmOutput(pcmOutput);\n')
    track = 'sdk/android/src/java/org/webrtc/audio/WebRtcAudioTrack.java'
    before(track, '  private class AudioTrackThread extends Thread {', '''  private JavaAudioDeviceModule.PcmOutput pcmOutput;
  void setPcmOutput(JavaAudioDeviceModule.PcmOutput output) { pcmOutput = output; }

  @CalledByNative
  private int getPlayoutDelayMs() { return pcmOutput == null ? -1 : pcmOutput.delayMs(); }

''')
    replace(track, '      assertTrue(audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING);',
            '      assertTrue(pcmOutput != null || audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING);')
    replace(track, '        int bytesWritten = audioTrack.write(byteBuffer, sizeInBytes, AudioTrack.WRITE_BLOCKING);',
            '        int bytesWritten = pcmOutput != null ? pcmOutput.write(byteBuffer, sizeInBytes)\n            : audioTrack.write(byteBuffer, sizeInBytes, AudioTrack.WRITE_BLOCKING);')
    replace(track, '        if (useLowLatency) {', '        if (useLowLatency && pcmOutput == null) {')
    before(track, '    // Get the minimum buffer size required', '''    if (pcmOutput != null) {
      return pcmOutput.open(sampleRate, channels) ? byteBuffer.capacity() : -1;
    }

''')
    before(track, '    assertTrue(audioTrack != null);\n    assertTrue(audioThread == null);', '''    if (pcmOutput != null) {
      assertTrue(audioThread == null);
      audioThread = new AudioTrackThread("WebRtcPcmProducer");
      audioThread.start();
      return true;
    }
''')
    replace(track, '    logUnderrunCount();', '    if (pcmOutput == null) logUnderrunCount();')
    replace(track, '  private int getBufferSizeInFrames() {',
            '  private int getBufferSizeInFrames() {\n    if (pcmOutput != null) return -1;')
    before(track, '  private void releaseAudioResources() {', '')
    replace(track, '  private void releaseAudioResources() {',
            '  private void releaseAudioResources() {\n    if (pcmOutput != null) pcmOutput.close();')
    before('sdk/android/src/jni/audio_device/audio_device_module.h', '  virtual ~AudioOutput() {}',
           '  virtual int PlayoutDelayMs() const { return -1; }\n')
    replace('sdk/android/src/jni/audio_device/audio_device_module.cc',
            '    *delay_ms = playout_delay_ms_ / 2;\n    RTC_DCHECK_GT(*delay_ms, 0);',
            '    const int measured = output_->PlayoutDelayMs();\n    *delay_ms = measured >= 0 ? measured : playout_delay_ms_ / 2;')
    before('sdk/android/src/jni/audio_device/audio_track_jni.h', '  int GetPlayoutUnderrunCount()',
           '  int PlayoutDelayMs() const override;\n')
    before('sdk/android/src/jni/audio_device/audio_track_jni.cc', 'int AudioTrackJni::GetPlayoutUnderrunCount()', '''int AudioTrackJni::PlayoutDelayMs() const {
  return Java_WebRtcAudioTrack_getPlayoutDelayMs(AttachCurrentThreadIfNeeded(), j_audio_track_);
}

''')
    # Surface timestamps are presentation times in the receiver clock, not RTP/source PTS.
    decoder = 'sdk/android/src/java/org/webrtc/AndroidVideoDecoder.java'
    replace(decoder, '      codec.configure(format, surface, null, 0);', '''      boolean lowLatency = android.os.Build.VERSION.SDK_INT >= 30
          && codec.getCodecInfo().getCapabilitiesForType(codecType.mimeType())
              .isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency);
      if (lowLatency) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
      try {
        codec.configure(format, surface, null, 0);
      } catch (IllegalStateException | IllegalArgumentException rejected) {
        if (!lowLatency) throw rejected;
        Logging.w(TAG, "Low latency configuration rejected; retrying same hardware decoder");
        codec.release();
        try { codec = mediaCodecWrapperFactory.createByCodecName(codecName); }
        catch (IOException failure) { throw new IllegalStateException(failure); }
        format.removeKey(MediaFormat.KEY_LOW_LATENCY);
        codec.configure(format, surface, null, 0);
      }''')
    replace('sdk/android/src/java/org/webrtc/MediaCodecWrapperFactoryImpl.java',
            '      mediaCodec.releaseOutputBuffer(index, render);',
            '      if (render) mediaCodec.releaseOutputBuffer(index, System.nanoTime());\n      else mediaCodec.releaseOutputBuffer(index, false);')
    for name, source in files.items():
        (root / name).write_text(source)


if __name__ == '__main__':
    import sys
    apply(Path(sys.argv[1]))
