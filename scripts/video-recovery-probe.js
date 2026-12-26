// Virtual time, no screen access or sockets. Model a Windows FFmpeg sender
// with a 60 Hz, 20 Mbps viewer. Frames here are inputs, not measured FPS.
import { AdaptiveFrameRate, AdaptiveVideo, VideoFeedback } from '../src/adaptive-video.js';

function simulate(name, sample, { pressureSeconds = 20, seconds = 180, driftPpm = 0 } = {}) {
  let ms = 0;
  const now = () => ms;
  const rate = new AdaptiveVideo(12_000_000, now, 20_000_000);
  const cadence = new AdaptiveFrameRate(60, now, 60);
  const feedback = new VideoFeedback(now, now);
  const snapshots = [];
  for (let i = 1 - pressureSeconds; i <= seconds; i++) {
    // Reproduce the Windows single-display DXGI cadence caps.
    const fps = rate.rate < 1_000_000 ? 20 : cadence.fps === 60 && rate.rate < 3_000_000 ? 30 : cadence.fps;
    for (let f = 0; f < fps; f++) {
      ms = (i + pressureSeconds - 1) * 1000 + Math.round(f * 1000 / fps);
      feedback.receive({ codec: 'h264', time: ms - 4 - Math.floor(ms * driftPpm / 1e6) });
    }
    ms = (i + pressureSeconds) * 1000;
    const { peak = 0, queued = 0 } = i <= 0 ? { peak: 180 } : sample(i);
    const report = { ...feedback.report(), rttMs: 8, needKey: false };
    report.delayMs = Math.max(peak, report.delayMs);
    rate.feedback(report, queued, true);
    cadence.feedback(report, rate.rate, queued);
    if (i === 0 || i === seconds || (i > 0 && i % (seconds > 180 ? 600 : 60) === 0)) {
      snapshots.push({ scenario: name, second: i, peakMs: report.delayMs, targetMbps: rate.rate / 1e6,
        cadenceFps: cadence.fps, simulatedFrames: report.frames });
    }
  }
  return snapshots;
}

console.table([
  ...simulate('clean', () => ({})),
  ...simulate('45 ms once per 7 s', i => ({ peak: i % 7 ? 0 : 45 })),
  ...simulate('25 ms every second', () => ({ peak: 25 })),
  // This supplies persistent backlog directly to the controller. Transient
  // queue samples are filtered by VideoHost, covered by tests/video.test.js.
  ...simulate('20 KiB persistent', () => ({ queued: 20 * 1024 })),
  ...simulate('clock +50 ppm', () => ({}), { pressureSeconds: 0, seconds: 3600, driftPpm: 50 }),
]);
