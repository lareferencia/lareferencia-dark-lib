# Deferred reservations across a harvester restart

On 2026-12-06 we ran the harvester, Minter, PostgreSQL and a private Besu chain on an isolated Docker network in Omarchy. A lab fixture created a harvested XOAI snapshot and launched stage once. Minter's authority reader injected the Besu response `-32603 / Internal error` during the outage. Every successful read used the lab chain. The second harvester process used the same database and snapshot, with the fixture disabled and without a recurring stage action.

| Case | Before shutdown | After restart |
| --- | --- | --- |
| Deadline in the future at restart | Three pending records, zero reservations | The deadline was 18:26:06 UTC. The background scan reopened the snapshot at 18:26:14. All three reached draft with three distinct ARKs and a NOID counter of three. |
| Deadline elapsed while the process was down | Page one staged two records. Minter refused page two with a pre-reservation 503 and its database still held two reservations. | On startup at 18:28:52 UTC the scan selected two records. Minter received one successful batch POST and two successful metadata PUTs. Page one's ARKs were unchanged. |

In a second two-page run with the final code, the harvester restarted at 18:30:30 UTC, before the 18:30:52 deadline. The recovery thread selected the two outstanding records at 18:31:01 UTC and both reached draft.

For both two-page runs we compared the sorted OAI ID and ARK pairs in both databases. All four matched. Both databases reported draft state, the NOID counter was four, and the HTTP log showed one successful PUT per ARK across the entire run. The test stops at Minter staging. Blockchain publication is a subsequent worker operation.
