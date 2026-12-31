# Sensor warm-up

**Settings → Advanced → Sensor warm-up** controls a per-activation wait. It starts at the sensor's reported activation time, even if the app opens later. Reconnecting, switching the primary sensor and reopening the app do not start a new wait. A follower, an unknown sensor or a missing activation clock supplies no basis for starting one.

Warm-up is enabled by default. **Skip warm-up** on the dashboard or sensor card ends the app's wait for that activation. Turning off the master switch ends active waits. Neither action can make a driver produce a reading, override a device error or shorten a device-enforced startup phase. For example, Ottai still rejects records in its first ten minutes by record counter. Those records never reach app storage.

| Mode | Earliest finish | Time limit | Evidence for early finish |
| --- | --- | --- | --- |
| Light | 5 min | 10 min | 4 live samples with noise below 60 |
| Balanced (default) | 7 min | 15 min | 5 live samples with noise below 25 |
| Full | 15 min | 60 min | 5 live samples with noise below 10 |
| Vendor default | Sensor duration | Sensor duration | Clock only |

Adaptive modes use the existing trend engine on successive plausible sensor values in mg/dL. A measured residual of zero counts. Missing noise, duplicate timestamps, a gap over six minutes or a speed above 3 mg/dL per minute prevent early release. The sample window must span at least 45 seconds per interval on average. This avoids treating a smooth insertion ramp as a stable signal. A five-minute sensor may reach the cap before enough evidence arrives. Restarting clears the short in-memory sample window and preserves the deadline and any completed decision.

These thresholds are experimental product choices. Low noise does not establish accuracy. Reaching the time limit ends the app's wait even if noise remains high.

## Timing sources

Native sensors use the existing sensor record, including the Dexcom wear-duration correction. Managed drivers expose their own timing where available, including the Anytime and iCan profiles, MQ profile, Libre 3 activation record and Ottai or Syai preheat data. The driver value takes precedence over a family fallback. A fallback cannot identify every model or regional variant. For example, [Syai's FAQ](https://www.syai.com/customer-care/faq) describes 30 minutes, but without model-specific preheat data the shared Ottai driver falls back to one hour. The one-hour fallback also covers [Sibionics GS1](https://www.sibionicscgm.com/products/sibionics-gs1-continuous-glucose-monitoring-cgm-system-2) and [Medtrum Nano](https://tr.medtrum.com/donfile/D-IM883158WW-001%20TouchCare%20Nano%20CGM%20Quick%20start%20V1.07.pdf#page=10).

## What happens to readings

- Driver-accepted records keep their original timestamps, values and sensor identity in local storage. Internal phone and watch history transport carries the records and the warm-up decision. The device reading the sensor decides which sample ends warm-up. On a disconnected mirror, Skip or turning warm-up off queues a request. Held samples stay hidden until the sensor owner confirms the release. Both devices need a version that understands this decision.
- The app withholds live glucose, glucose alerts and announcements, normal chart points and statistics during warm-up. Signal loss monitoring continues to use incoming traffic. When warm-up ends, only the newest fresh live sample can be released. Otherwise the app waits for the next eligible reading.
- For **Exchange data** only, turn off **Delay readings and alerts**. Local readings, charts, statistics and glucose alerts then continue during the wait. Skip releases the newest fresh reading to waiting outputs without repeating local alerts.
- **Exchange data** selects which outputs use warm-up. All are selected by default. Deselect an output to let potentially noisy readings through at its usual cadence. Nightscout upload settings show the same **Use warm-up** switch. Changing a switch never enables an integration or sends a backlog of withheld readings.
- Glucy persists the excluded time ranges separately from the readings, per sensor and activation. Chart and statistics queries and delayed exports continue to exclude them after Skip, restart and history retries. The first eligible second belongs to the visible range, matching native timestamp precision. The raw store remains available for sensor recovery. Copying raw history alone to a new installation does not carry the exclusion ranges.
