# Oracle JDBC fetch size benchmark

Does the default fetch size of the Oracle JDBC driver still hurt with the 23ai/26ai driver,
which tunes the row prefetch adaptively? And does that tuning carry over between executions
of the same `PreparedStatement`?

```bash
./run.sh            # needs `docker compose` (Docker, or Podman with its docker shim); ~15 min
LATENCY_MS=2 ./run.sh   # added network delay per direction (default 1 ms, so 2 ms round trip)
```

`run.sh` downloads the drivers from Maven Central, starts Oracle Free 23.26.4 and
[Toxiproxy](https://github.com/Shopify/toxiproxy) (to simulate network latency), runs
[`Bench.java`](Bench.java) for each driver twice (directly and through Toxiproxy) and writes
[`results/results.csv`](results/results.csv) and [`results/RESULTS.md`](results/RESULTS.md).

## What is measured

- Query `select id, pad from bench_<narrow|wide> where id <= ? order by id`, reading every row;
  `narrow` has a 20-character column, `wide` a 500-character one.
- Result sizes: 5, 50, 300, 5 000 and 50 000 rows.
- Modes: driver default, `setFetchSize(100)`, `setFetchSize(500)`, connection property
  `defaultRowPrefetch=500`, and `oracle.jdbc.fetchSizeTuning=0` (adaptive tuning off, fixed 10).
- Drivers: `ojdbc8` 19.33, `ojdbc11` 21.24, `ojdbc17` 23.26.4.
- Every case runs one `PreparedStatement` three times; round trips come from
  `v$mystat` (`SQL*Net roundtrips to/from client`), time is the median of one execution
  over all measured runs and their three executions.

Spring's `JdbcTemplate` and Hibernate only pass the fetch size on to the driver
(`hibernate.jdbc.fetch_size`, `JdbcTemplate.setFetchSize`), so plain JDBC shows what they get.

## Results

Round trips and median time per execution, narrow rows, 2 ms network round trip; the explicit fetch sizes
behave the same on all three drivers (times from 19.33 for the fixed 10, otherwise from 23.26)
(full table: [`results/RESULTS.md`](results/RESULTS.md)):

| Rows | 19.33 / 21.24 default (10) | 23.26 default (adaptive) | `setFetchSize(100)` | `setFetchSize(500)` or `defaultRowPrefetch=500` |
|---:|---:|---:|---:|---:|
| 5 | 1 rt, 2.4 ms | 1 rt, 2.5 ms | 1 rt, 2.5 ms | 1 rt, 2.4 ms |
| 50 | 6 rt, 13.4 ms | 4 rt, 9.1 ms | 1 rt, 2.4 ms | 1 rt, 2.4 ms |
| 300 | 31 rt, 68 ms | 5 rt, 11.5 ms | 4 rt, 9.0 ms | 1 rt, 2.3 ms |
| 5 000 | 501 rt, 1 101 ms | 23 rt, 52 ms | 51 rt, 114 ms | 11 rt, 25 ms |
| 50 000 | 5 001 rt, 10 995 ms | 203 rt, 460 ms | 501 rt, 1 115 ms | 101 rt, 237 ms |

1. **The adaptive tuning restarts for every execution.** Executions 1, 2 and 3 of the same
   `PreparedStatement` need exactly the same number of round trips in every case, so nothing
   is carried over (statement caching was not enabled).
2. **23ai/26ai is far better than the old fixed 10 rows**, from 50 rows on: 23 instead of 501
   round trips for 5 000 rows. It starts small, though, so a result of 50 rows still needs 4 round trips.
3. **With network latency, an explicit fetch size of 500 wins or ties in every case**: 1 round trip up to
   300 rows and about half the round trips of the adaptive tuning for large results. With it set,
   the 23.26 driver behaves like a fixed fetch size (round trips = rows / 500 + 1).
4. **A small explicit fetch size (100) is worse than the adaptive tuning** for large results
   (51 vs 23 round trips for 5 000 rows): if you set it, set it high enough.
5. **Without latency (localhost) the round trips cost little.** Up to a few hundred rows every mode
   is below a millisecond. For large results the old fixed 10 still costs tens of milliseconds
   (19.33, 50 000 narrow rows: 67 ms vs 9 ms with 500), while the 23.26 default is close to 500
   and with wide rows even faster (50 000 rows: 24 ms vs 34 ms), since larger fetch buffers
   save nothing without latency.

Bottom line: with the 23ai/26ai driver and a real network between the application and the database,
still set a fetch size (e.g. `defaultRowPrefetch=500` on the
connection, which also covers `JdbcTemplate` and plain JDBC, or `hibernate.jdbc.fetch_size=500`).

## Not covered

- Memory: a larger fetch size needs larger fetch buffers per statement; check it with your
  widest columns before going much above 500.
- Real networks, RAC, statement caching (`oracle.jdbc.implicitStatementCacheSize`), LOB columns.
- Oracle Free only; older database versions may behave differently.

Port 8474 (Toxiproxy API) must be free on localhost. Rootless Podman needs `oracle.net.disableOob=true`, which `Bench.java` sets; it does not affect fetching.

## License

MIT for the code in this repository. The Oracle JDBC drivers (Maven Central) and the Oracle Database Free
image are downloaded at run time and covered by Oracle's own license terms.
