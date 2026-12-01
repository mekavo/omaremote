# Video quality presets

The authenticated host advertises three bounded video profile identifiers in
`/health.capabilities.video_quality_profiles`:

- `balanced` — the accepted current encoder defaults: 60 fps, x264 CRF 18,
  VBV maxrate 8000 kbps, buffer 32000 kbps, GOP 90.
- `text_clarity` — 60 fps, CRF 16, maxrate 10000 kbps, buffer 40000 kbps,
  GOP 90. This improves the bitrate/quality budget for text; it is not
  lossless.
- `save_data` — 45 fps, CRF 22, maxrate 4500 kbps, buffer 18000 kbps, GOP
  90. Actual data use and visual quality depend on desktop content and the
  network path.

`POST /media/start` accepts the optional `video_quality_profile` string. An
omitted field selects `balanced`, preserving the accepted current encoder
configuration. Unknown, malformed, or oversized values are rejected before
media launch. The host passes the validated profile to the private media
worker; the worker applies only the bounded recorder parameters and confirms
the profile in its initial `ready` event. The host rejects a mismatched worker
 confirmation.

This is a coordinated host/worker package contract: an older custom media
helper that emits only the legacy `{ "type": "ready" }` event is rejected by
the new host. The accepted host and worker are upgraded together; rollback
uses the matching older host/worker bundle rather than mixing versions.

Successful media-start responses include `video_quality_profile` alongside the
session and geometry fields. The profile affects encoder constraints only; it
does not alter desktop geometry, resize guards, leases, input fencing, or
recovery behavior. No profile promises lossless text, fixed latency, or a
particular result on a physical network/device.

## Host information

Authenticated `GET /host/info` returns versioned, bounded metadata:

```json
{
  "version": 1,
  "os_name": "…",
  "host_version": "…",
  "session": "hyprland",
  "cpu_model": "…",
  "memory_total_mib": 30720
}
```

OS name comes from `/etc/os-release`; CPU and memory are optional values read
from bounded `/proc` files. Missing optional files are omitted. No serials,
environment variables, credentials, or shell commands are used. The endpoint
is authenticated and intended for an asynchronously fetched, address-and-TLS-
identity keyed client cache; it is not a connection or game-performance
probe.
