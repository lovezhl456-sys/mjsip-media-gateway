// Run before clicking Dial. The synthetic microphone and the player share one recording clock.
async (page) => {
  await page.evaluate(() => {
    window.__stereoProbe = { stats: [], saved: null };
    const state = window.__stereoProbe;
    const player = document.getElementById("remote");
    const original = RTCPeerConnection.prototype.setRemoteDescription;
    RTCPeerConnection.prototype.setRemoteDescription = function (...args) {
      state.connection = this;
      return original.apply(this, args);
    };
    navigator.mediaDevices.getUserMedia = async () => {
      const context = new AudioContext({sampleRate: 48000});
      const microphone = context.createMediaStreamDestination();
      microphone.channelCount = 1;
      const tone = context.createOscillator();
      tone.frequency.value = 733;
      const volume = context.createGain();
      volume.gain.value = 0.22;
      tone.connect(volume).connect(microphone);
      tone.start();
      await context.resume();
      microphone.stream.getAudioTracks()[0].addEventListener("ended", () => context.close(), {once: true});

      state.release = () => context.close();
      state.start = async () => {
        if (player.paused || !player.srcObject || context.state !== "running") {
          throw new Error("Browser playback is not active");
        }
        const mix = context.createChannelMerger(2);
        // Capture the actual media element output after WebRTC receiving and playout.
        const playback = player.captureStream();
        const remote = context.createMediaStreamSource(playback);
        volume.connect(mix, 0, 0);
        remote.connect(mix, 0, 1);
        const destination = context.createMediaStreamDestination();
        mix.connect(destination);
        const recorder = new MediaRecorder(destination.stream, {mimeType: "audio/webm;codecs=opus"});
        const chunks = [];
        recorder.ondataavailable = ({data}) => {
          if (data.size > 0) chunks.push(data);
        };
        recorder.onstop = async () => {
          const data = new Blob(chunks, {type: recorder.mimeType});
          const result = await fetch("/media-capture/browser-stereo.webm", {method: "POST", body: data});
          state.saved = {status: result.status, bytes: data.size};
          volume.disconnect(mix);
          remote.disconnect(mix);
        };
        state.startedAt = performance.now();
        const poll = setInterval(async () => {
          if (!state.connection) return;
          const reports = await state.connection.getStats();
          const audio = Array.from(reports.values()).find(report => report.type === "inbound-rtp"
              && report.kind === "audio");
          if (audio) {
            state.stats.push({
              offsetMs: performance.now() - state.startedAt,
              packetsReceived: audio.packetsReceived,
              packetsLost: audio.packetsLost,
              concealedSamples: audio.concealedSamples,
              silentConcealedSamples: audio.silentConcealedSamples,
              concealmentEvents: audio.concealmentEvents,
              jitter: audio.jitter,
            });
          }
        }, 250);
        state.stop = () => {
          clearInterval(poll);
          if (recorder.state === "recording") recorder.stop();
        };
        recorder.start(1000);
      };
      return microphone.stream;
    };
  });
}
