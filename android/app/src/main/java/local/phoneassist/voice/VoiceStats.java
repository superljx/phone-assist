package local.phoneassist.voice;

import org.webrtc.RTCStats;
import java.util.Locale;
import java.util.Map;

/** Read only aggregate audio counters, never ICE addresses or candidate IDs in the UI. */
final class VoiceStats {
    private long received = -1, lost;
    private String stream;

    String describe(Map<String, RTCStats> report) {
        String route = "检测中", delay = "—", loss = "—";
        for (RTCStats stat : report.values()) {
            var fields = stat.getMembers();
            if (stat.getType().equals("transport")) {
                var pair = report.get(fields.get("selectedCandidatePairId"));
                if (pair == null) continue;
                var path = pair.getMembers();
                var local = report.get(path.get("localCandidateId"));
                var remote = report.get(path.get("remoteCandidateId"));
                if (local != null && remote != null) route = relay(local) || relay(remote) ? "TURN" : "直连";
                if (path.get("currentRoundTripTime") instanceof Number seconds)
                    delay = Math.round(seconds.doubleValue() * 1000) + " ms";
            } else if (stat.getType().equals("inbound-rtp") && fields.get("packetsReceived") instanceof Number ok
                    && fields.get("packetsLost") instanceof Number missing) {
                long count = ok.longValue(), errors = missing.longValue();
                if (stat.getId().equals(stream) && count >= received) {
                    long dropped = Math.max(0, errors - lost), total = count - received + dropped;
                    if (total > 0) loss = String.format(Locale.ROOT, "%.1f%%", dropped * 100.0 / total);
                }
                received = count;
                lost = errors;
                stream = stat.getId();
            }
        }
        return route + " · 往返 " + delay + " · 丢包 " + loss;
    }
    private boolean relay(RTCStats candidate) { return "relay".equals(candidate.getMembers().get("candidateType")); }
}
