# Share thermal-zone discovery across hardware temperature metrics

The performance sampler resolves CPU, GPU and RAM temperature sources
independently. Their lookups use the same numbered
`/sys/class/thermal/thermal_zoneN/type` files, and the thermal-zone topology is
stable for the daemon lifetime.

The sampler builds one small index of zone IDs and caches each zone's type
string, including missing or unreadable entries. CPU and GPU keep their
existing matching rules, temperature-file validation and direct-path
fallbacks. RAM temperature uses zones labelled with `ddr`, `dram`, `memory` or
a `mem` prefix, validates the reading, and caches the selected `/temp` file.
If firmware does not expose a matching RAM sensor, the dashboard reports the
reading as unavailable rather than showing a fabricated value.

The additional RAM lookup reuses the existing zone index and type cache; it
does not reopen the zone type files or change the two-second sampling cadence.
No measured steady-state frame-time improvement is claimed.

## Static review

- CPU, GPU and RAM temperature resolvers consume the same cached type index.
- The index is initialized lazily and then reused by the single-threaded
  performance sampler.
- A missing type file remains a null entry and is not retried.
- Runtime temperature values continue to be read live from each selected
  `/temp` file.
- RAM temperature remains unavailable on firmware without a DDR/DRAM sensor.

No build, project tests, benchmark, or on-device verification was run.
