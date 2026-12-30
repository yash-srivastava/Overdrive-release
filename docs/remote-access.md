# Proximity access: setup and troubleshooting

This guide describes the proximity lock and unlock implementation shipped in
this repository. It is an operator reference, not a certification of a vehicle
or firmware combination. Use a parked, supervised vehicle for hardware
acceptance; source and emulator tests cannot establish the behavior of its
Bluetooth, key-search, bodywork or lock APIs.

## Start with observation

Open the **Proximity** page in the local dashboard. Monitoring, automatic unlock
and automatic lock are disabled by default. **Learning mode** (`dryRun`) is on
by default: decisions are recorded without sending a vehicle command. Keep it
on while checking the selected phones, their Near/Away thresholds, the key fob
observations and the vehicle's local power, door and lock state. Do not infer
that an unavailable state means a closed door or a locked vehicle.

Phone detection requires the configured Bluetooth keep-alive path and fresh
collector observations. Key fob detection and key fob locking are separate
settings; enabling fob locking requires fob detection. Adding a bonded phone
to the roster does not, by itself, enable automatic commands.

Before supervised actuation, check the intended lock/unlock switches, roster,
safe-zone restrictions and effective settings. A safe-zone restriction needs
at least one selected zone. The handler revalidates the selected geometry and
settings before a command; changing settings can invalidate an existing
decision. Keep an independent way to access the vehicle during acceptance.

## Phone access while powered on in Park

On an explicitly selected DiLink 5 Sealion 7, **Allow phone locking while powered
on in Park** allows walk-away locking after a witnessed driver exit. Only the
driver's seat is checked. Passengers or pets can remain in the car with climate
running. Return unlock has a separate switch that defaults off. Enabling it
allows a trusted phone's Bluetooth signal to unlock a running car that OverDrive
locked during this parking session. A relayed Bluetooth signal could unlock
the car while the trusted phone is away. Turning off Automatic lock, Automatic
unlock, or powered Park locking clears return-unlock consent. After turning the
prerequisite back on, enable return unlock again if you want to use it.

If you unlock a car that OverDrive locked during this visit, either with the
phone or with the physical key, the relock delay applies while all doors and
lids stay closed. Opening the boot or a door cancels that timer. Once everything
is closed, a fresh phone departure can relock the car. If OverDrive misses a
door reading during the return, it also waits for a fresh departure.

The feature requires a driver-seat location and fresh reads of on-change gear
and driver occupancy properties. If Android omits the standard driver location
or gear property, OverDrive can use the car's explicit steering-wheel position
or the Sealion 7 gear-status property, respectively. If the car cannot report
driver vacancy, powered locking stays inactive.

### Check the cabin signals in Learning mode

Keep the physical key with you. In Proximity, enable **Learning mode**, select
an enabled paired phone, turn on monitoring and **Keep Bluetooth on while parked**,
then enable **Allow phone locking while powered on in Park** and save. Leave
Learning mode on throughout this check. It disables vehicle commands.

1. With the vehicle stationary and powered in Park, sit in the driver seat
   with the belt buckled. Unbuckle while staying seated. Pause for a few phone
   samples at each step.
2. Open and close the driver door while still seated. Then exit and close the
   door. Have a passenger enter the front passenger seat with the driver seat
   empty. Finally, have the driver sit down again.
3. With the driver seated and in control, record a normal shift out of Park
   and back to Park. The gear's native event timestamp should stay fixed while
   Park is held and advance when the gear changes.

In the app logs, filter for `PoweredParkedCabin`. Compare the changes to that
sequence. The rows use offsets from the start of the local collector session.
`0x1540010a` is the Android driver location. `0x15400bb0` is driver-seat
occupancy when the bracketed area matches the physical driver seat (1 left,
4 right). Android reports 1 for vacant and 2 for occupied. `0x11400400` and
`0x21406406` are Android and OEM gear respectively. The OEM Park code is 1.
`not_listed` means the app could not see that property in the vehicle service.

Check that `configuredDoorArea` matches the physical driver seat and the
vehicle's configured drive side. The first two entries of `doorsByArea` are
the driver and passenger doors. A value of 1 means open and 0 means closed.
`driverBeltRaw` and `passengerSeatRaw` read distinct SDK sensors.
`omsDriverRaw` is a diagnostic reading only when the ADAS SDK exposes and
advertises its driver-detection feature. Its values need physical verification.
An unchanged zero, a missing sensor or an unbuckled belt cannot establish an
empty driver seat.

Once the physical signals are verified, supervised return testing should cover
both a return without opening any door and a return to open and close the boot
before walking away again. Keep the physical key with the tester.

## Climate preconditioning presets

On an explicitly selected DiLink 5 Sealion 7, remote preconditioning can open an
additional arrival window for a trusted phone. BYD app starts, OverDrive presets,
automations and MQTT can all initiate a cloud climate session. The car must report an active
remote-start session, Park, zero speed, a released brake, a locked door and closed doors
and lids. The READY indicators can stay low during climate operation or rise together
with heating. A brake event, an observed unlock or a cabin door opening during the
session closes the window. A driver belt reminder, when available, also blocks unlock.
The buckle can report fastened while remote heating runs in an empty car.
OverDrive must already be observing the locked car and closed cabin doors when
the remote session starts. If the collector restarts during heating or loses
that observation, a new remote session is required for preconditioning unlock.
With this option enabled, a trusted phone must show sustained weak connected Away readings
before reaching Near. The minimum Away time is the configured Near dwell with a
two-second floor. The approach can begin before heating starts. Ending heating while
the phone stays beside the car does not create another arrival, and a short Bluetooth
dropout on its own does not establish Away. With this option enabled, a pending Bluetooth
reconnect is checked at the connected sampling interval during preconditioning or when
the vehicle reading is unavailable. This does not shorten the retry interval, count a
request as a connection or authorize an unlock with an expired reading.
OverDrive records the used session before dispatch so restarting it cannot grant
another unlock for the same session. Pairing, safe zones and Learning mode still apply.

Local preconditioning unlock requires the OEM door-control permissions granted to
the installed app, verified write polarity for this firmware and an unarmed alarm.
Cloud unlock during preconditioning has a separate opt-in that defaults off, including
for owners with an existing cloud fallback preference. It requires vehicle confirmation,
enabled cloud fallback, and an authenticated account whose VIN matches the physical car.
OverDrive reads the OEM session and its transition timestamp from a fresh car-service
snapshot. During remote heating it also requires fresh adapter readings for Park,
zero speed and a released brake. A heating-only session is eligible when it reports
the same remote-start state. The setting starts off and only extends phone unlock. During the signed-build
test, record the OEM vehicle state for a BYD app start, a local cabin start, and
locking with climate already running. State changes appear in the proximity log.

On other models, a router-confirmed remote climate session can also allow local
proximity unlock while parked with the doors closed and no driver detected.
A dashboard climate preset can issue a full local power-on, making proximity
unlock ineligible even while the car is locked. On supported legacy platforms, when
monitoring and automatic unlock are enabled outside Learning mode, a locked,
confirmed-off vehicle prefers timed BYD cloud preconditioning if the cloud route
is available and its existing safety checks pass. Local-only policies and normal
in-cabin climate operation are unchanged. If cloud admission fails, the remote
request is refused (including a rate limit), or the cloud attempt fails before
OPENAIR could have been dispatched, the normal wake/routing path is restored.
It may still power the vehicle on and proximity unlock may remain unavailable.
A possibly dispatched OPENAIR is never followed by a local wake; cancellation
also stops the fallback. Locks and ordinary cloud fallback still require confirmed
power-off. Optional local airflow, fan and seat settings may not be available during a remote session. Keep an independent
means of access and check the live power state and command route during acceptance.

## Calls, media and wireless phone projection while parked

**Keep Bluetooth on while parked** is a shared radio setting, not a
proximity-only Bluetooth mode. On some head units, hands-free calls, media
and wireless phone projection can remain connected after switch-off. A call
may therefore be routed to the parked car instead of the handset. This can
occur even with Proximity monitoring off because the radio setting is independent.

The current phone collector reads RSSI only for a live connection to the
approved phone (`BluetoothAccessMonitor`, `BluetoothRssiReader`). Its parked
recovery path (`BluetoothPhoneReconnectController`) actively requests the car's
hands-free client (HFP) connection to bonded phones where supported. The car
and phone may also reconnect profiles independently. Disconnecting HFP can
remove the link used for proximity, and recovery may reconnect it.

### Keep calls and music on the phone while parked

The Proximity page has an experimental, default-off setting with this name.
Keep proximity monitoring and **Keep Bluetooth on while parked** enabled,
select the intended bonded phones, enable the audio option and save the rules.
Keep Learning mode on during acceptance.

On Android 10 head units, a parked car then links to a roster phone with a plain
classic Bluetooth connection (`ParkedPlainLink`) instead of hands-free. Phones move
their calls to any hands-free device that connects, even during a call; this link
carries neither calls nor music, and RSSI is read from it in the same way. It is an idle
connection to the phone's Bluetooth file sharing, which every paired device may open and
which asks nothing until a file is sent; while it is held, the phone can't receive a
Bluetooth file from another device. A phone without file sharing, such as an iPhone, or
one that refuses it, gets a classic GATT connection instead.

The car connects hands-free by itself when its Bluetooth comes on, when a door opens and
for ten minutes after it lost the phone, so the plain link is added beside it. Once that
holds, `ParkedPhoneAudioGuard` turns off the car's own switch for the phone's calls (the
hands-free profile priority, which the car's Bluetooth page also sets) and disconnects
hands-free, so it also stays away when the phone leaves and returns. At power-on it puts
the switch back to what it was and asks for hands-free, which the car itself does not do
then. If BYD's service refuses because another phone used hands-free last, OverDrive
starts the car's own reconnect instead. A phone that refuses both links gets hands-free
back until the car powers on. A phone that has held one before has its calls switched off
as soon as the parked car's Bluetooth is on, also when it has already left, because its
driver can be gone before the first link is up.

What the switch was is saved before it changes, and put back after a crash. Only
removing OverDrive, or installing a version without this, while the car is off leaves it
off; tapping the phone in the car's Bluetooth list turns it on again. Automations still
see a phone that is held this way as connected.

On other Android versions, and while hands-free holds the phone with vehicle power confirmed off,
`ParkedPhoneAudioGuard` attempts to refuse HFP call-audio routing without
tearing down HFP itself, and to disconnect the media audio profile (A2DP).
Many Android 10 to 12 head units do not implement the call-audio part.
The guard requests restoration when power is on or unknown, the option is
turned off or the collector stops. It also attempts to recover persisted
restoration records after an app restart. These operations are best effort:
firmware may reject the profile calls, a phone may still ring in the car, and
media can reconnect independently. Wireless phone projection is not controlled
by this option. A successful audio change does not prove that RSSI remains
available or that a proximity decision is safe.

Check that calls and music stay on the handset, that fresh RSSI continues to
arrive, and that the normal audio routing returns after power-on or disabling
the option. Use the handset's audio output selector if a call is routed to the
parked car. Turning off the shared parked Bluetooth setting is an alternative
only if parked phone proximity is not required; it also affects other users of
the shared setting. Supported key fob rules are independent of phone reconnect.
Do not rely on automatic phone locking or unlocking after changing Bluetooth
profiles until supervised acceptance with Learning mode and an independent key.

### Use physical key fob proximity without a phone connection

On a supported vehicle, choose **Prepare keyfob-only learning mode** in the
phone roster. This prepares a draft with every approved phone disabled,
key fob detection enabled and Learning mode on. It retains the roster and
calibration, the master and action switches, and the shared Bluetooth
preference. Select **Save rules** to apply it; if monitoring is off, enable it
after saving. For departure locking, separately check key fob departure
locking support and the automatic lock and key fob locking switches.
Observe the physical key fob in Learning mode before considering commands,
and keep an independent means of access.

The shortcut does not unpair phones or disconnect calls, media or projection.
After the phone collector stops, Proximity does not request phone reconnects
for the disabled roster. Other Bluetooth users or the firmware may still
connect independently. A phone-only setup cannot use this mode in place of
a supported physical key fob.

### Key fob proximity in Automations

On supported vehicles, **Key Fob Proximity** is a separate trigger and condition
with Near, Away and Unknown values. Enable Proximity and physical key fob
detection, then leave Learning mode only after supervised observation. Neither
a trusted phone nor key fob departure locking is required. Near is recent
vehicle-reported detection, not a continuous distance measurement. A confirmed
unlock can retain Near for entry for up to 15 seconds from the detection while
fresh scope/heartbeats continue. Relocking, power-on, invalid or stale evidence
end the entry window. Away requires a fresh vehicle absence report; silence
does not imply Away. Expired evidence is hidden without a new trigger edge;
actual source loss or an ineligible scope invalidates previously seen evidence.
After a confirmed Proximity lock, Near is suppressed until a fresh native Away
or the configured post-lock quiet deadline. BYD100F and the D50F experiment
do not publish actionable evidence.

For arrival power-on, use Near together with confirmed power Off, central lock
Unlocked, driver door Open and an arrival-only arm/disarm variable. Start with
a non-actuating rule and validate the signal and timing on the parked vehicle
before enabling power-on. Do not use this signal alone to lock or power off.

### Can phone proximity work without a connection?

Bluetooth Low Energy (BLE) scan results can contain advertisement RSSI without
a connection, but the current collector does not scan for advertisements.
Leaving the radio on alone does not guarantee usable proximity observations.
A connectionless alternative would need independently validated phone identity,
background advertising availability, signal freshness and absence handling on
the target phones and head units. A missing advertisement is not proof that a
phone has left, and an advertisement's RSSI alone does not authorize a vehicle
command. Do not substitute scan results for the existing connection evidence.

The Advanced Proximity page's **Connectionless BLE signal (experimental)**
card can run a single five-second scan or repeat scans while the page is
visible. Disable and save proximity monitoring, or keep it enabled with key
fob detection on and every approved phone disabled in the saved roster.
Key-fob-only rules continue to operate independently of the scan. The phone
collector must be stopped in either case; an enabled phone roster blocks the
scan even if parked Bluetooth keep-alive is off. Keep the car's Bluetooth radio
on, and advertise a custom service UUID on the phone without pairing or
connecting. Enter that UUID and select **Repeat scans while this page is
visible**, then **Start monitoring**. Each scan is followed by an eleven-second
interval to respect the app's scan cooldown. **Stop**, leaving the page,
turning Advanced mode off or saving settings from the page stops further
requests. A change to saved rules that enables a phone collector or pauses
Proximity also prevents further scans or discards the result at completion;
an already requested scan may finish within its existing five-second window.
A missing signal, a stopped scan or a failure is not evidence of departure.
This foreground diagnostic does not reconnect phones, enable the radio,
change audio profiles, run in the background or drive automatic access. Other
Bluetooth users and firmware can still connect profiles independently. Phone-based
automatic lock/unlock without a connection is not supported.

For a diagnostic report, record the head-unit model and firmware, phone model
and OS, app version, operating mode, whether wireless projection and call/media
profiles remain connected after switch-off, whether proximity still receives
fresh RSSI, and whether normal connections return after power-on. Include the
Proximity status and relevant `Phone observation:` and `Parked phone audio:`
log entries around those transitions, with device addresses and other personal
details redacted.

## What a decision and its result mean

The phone, fob-event and fob-presence evaluators produce different observations.
They share the final dispatch gate, not a single interchangeable signal. The
gate checks that the action is still enabled, the settings revision is current,
Learning mode is off, the observation is fresh, the vehicle is confirmed off,
and the direction remains supported. A phone decision also requires its
Bluetooth keep-alive path. Lock commands require the applicable closure and
multi-source consensus checks. A fresh key approach or Present result can
veto a phone lock even when the optional wait for a key search is off.

**Confirmation.** A command being accepted by an SDK or a cloud endpoint is
different from a local lock-state readback confirming its target. The DiLink 5
gate and confirmation use the LEFT-front door lock evidence; this does not
prove that every passenger-door lock followed the command. Lock safety checks
also examine doors, hood and trunk. For example, the implementation can report
`Close all doors, hood and trunk: trunk open` or `front-right door unknown`.
Check the named closure or missing observation rather than treating an unknown
value as closed.

The event list distinguishes these outcomes:

| Outcome | Meaning |
| --- | --- |
| `dry_run` | Learning mode recorded the decision; no vehicle command was sent. |
| `blocked` | A guard prevented the command, or a command in that direction was already in progress. |
| `accepted` | A command was accepted and confirmation is pending. |
| `sent` | The SDK accepted the command with vehicle confirmation disabled. |
| `confirmed` | Local readback confirmed the target under the selected confirmation policy. |
| `unconfirmed` | Acceptance did not produce the required local confirmation. |
| `cloud_acknowledged` | The cloud acknowledged the command, but local readback did not confirm it. |
| `failed` | The attempted command/confirmation sequence failed; inspect its detail. |

**Cloud fallback actuator** (17 Oct).

`cloudFallback` defaults to on; saving it as `false` disables this additional
actuator. When a local proximity lock/unlock is refused or remains unconfirmed,
the handler may send the same direction once through
`VehicleCommandRouter.executeCloudOnly`: `OPENDOOR` for unlock and `LOCKDOOR`
for lock. The DiLink 5 typed-none case can send that cloud leg immediately after
the local write, because that typed rail cannot read back its own write. This
is an actuator fallback: cloud state does not supply the proximity gate or its
confirmation. Cloud credentials and an available command route are still
required. The local route can use `RemoteKeyControl`; availability varies by
platform and configuration.

The cloud leg continues the same dispatched decision inside its 30 s budget,
reserving time for a remaining local confirmation window. Before sending it,
the handler checks the current settings revision, master and fallback switches,
Learning mode, decision revocation, local power, local before-state and, for a
lock, the closures. Revalidation failure skips the cloud leg. A local state
already at the target suppresses a duplicate command. A single bounded helper
performs the cloud request; interruption or budget expiry cancels that request
without a retry by this helper.

The original observation's age limit applies to the first local dispatch.
The continuation uses `decisionStillCurrent` and the phone guard's
`allowsIgnoringObservationAge` to check revocation without expiring solely
because that original observation has aged. This does not discard source,
generation, direction, latest-signal or safe-zone checks. Fob presence still
requires healthy, current absence evidence. A new conflicting signal can
invalidate the continuation.

A cloud acknowledgement without local readback is `cloud_acknowledged`, delivered
as an *unconfirmed* notification. It is never evidence that the vehicle is
locked. When confirmation is disabled in Advanced mode, the proximity cloud
fallback is disabled too: without the readback it cannot determine that a
fallback is needed.

Historical references named by the regression contracts are `log_NFKBZ3KU`,
`log_YSP3SY3Y` and `log_W5CFRJFW`. Those log artifacts are not distributed in this
public checkout. The behavior above is derived from the versioned implementation;
these identifiers are not independent test evidence or a claim that a specific
vehicle has been validated.

**Response time and confirmations** (18 Oct).

Normal-mode timing uses `nearWindowMs` 2 s, `nearDwellMs` 1 s, `windowMs` 6 s,
`dwellMs` 2 s, `cooldownMs` 10 s, `relockGraceMs` 10 s,
`postLockQuietMs` 10 s and `confirmWithVehicle` on. The evaluator's
`MIN_CONFIRMING_SAMPLES = 2` requires at least two Near readings for arrival and
two Away readings for the ordinary signal-based departure decision. The arrival
filter uses the last three readings within its configured arrival window;
the two-reading floor remains even when the configured dwell is short.

Confirmation runs on a single-use daemon thread named `proximity-confirm`.
The dispatch monitor is held for the gate and dispatch, not the full readback
or cloud wait, so confirmation no longer delays the next decision. A second
same-direction command is rejected with `Command already in progress` while
the previous confirmation is pending. An opposite-direction dispatch
supersedes the job by interrupting it: an "arrive, immediately leave" sequence must not
continue a stale unlock fallback after the newer lock decision. Inspect the
`Proximity: confirm action=` diagnostic for direction, result, path and timing.

Advanced mode exposes **Confirm with the car's lock state**. Turning it off
records `sent` after SDK acceptance and disables the readback, legacy unlock
re-send and proximity cloud fallback. "Command sent; vehicle confirmation off"
is not a confirmed lock-state result. The **Relock grace after unlock** can
delay relocking; observing a door opening releases that grace early. The
**Keyfob quiet period after lock** suppresses a lone fob detection immediately
after locking. These controls change response behavior; preserve sufficient
time for real observations on the target firmware.

Floors: the unlock window is at least 2 s, departure window at least 4 s,
confirmation dwell at least 1 s and cooldown at least 5 s. Relock grace and fob
quiet period are 3–30 s. The timing ceilings are unchanged: arrival and departure
windows are at most 60 s, dwell at most 30 s and cooldown at most 300 s. Key fob
locking uses a 5–300 s window in 5 s steps. These settings do not remove the
minimum confirming readings or the freshness guards.

*Migration of saved timing.* A deliberate save marks the five evaluator timing
keys with `timingExplicit`. Unmarked saved values equal to the earlier defaults
`15000/4000/4000/2000/30000` are replaced by the current defaults on read.
Unmarked values that differ from those defaults are retained as a prior custom
choice. Setting `timingExplicit` to false resets all five timing keys on the
next read. The page retains Advanced choices while normal mode uses its
effective defaults; reopening Advanced can restore those saved choices.

**Snappy defaults** (20 Oct).

Normal mode uses `confirmWithVehicle` on, `keyFobUnlockTrigger`
`near` (19 Oct), the timing defaults above and the following independent rails:

| Rail | Default | Advanced option | What the option protects against |
| --- | --- | --- | --- |
| Phone unlock | `unlockTrigger` `near` | Away → Near | A phone left inside the car unlocking it on signal fluctuation; the Away → Near option requires a departure before a return. |
| Phone departure by disconnection | 2 not-connected native reads at least 2 s apart | The configured departure dwell can require a longer span. | A single missed native connection read being treated as departure. |
| Phone lock and the key search | `lockWaitsForKeyAbsence` off | **Phone locking waits for the key search** on | A key left in the car: waiting requires confirmed absence rather than relying only on phones, while a fresh key approach/Present veto remains in either mode. |
| Absent roster phones | An eligible absent phone counts Away after 15 s when it never connected in this monitor generation and a fresh native read says the radio is on. | `phoneVetoesLock` continues to determine whether that phone participates in lock consensus. | An absent roster entry indefinitely vetoing another phone's confirmed departure; unknown or stale evidence still does not establish absence. |
| Fob unlock | `keyFobUnlockTrigger` `near` | **Unlock as soon as the key is detected** off selects Away → Near. | A detection without a preceding absence being treated as a return. |
| Fob lock | `keyFobLockSamples` 1 and `keyFobLockWindowMs` 5000 | **Absence results required** 2–3 and a longer **Keyfob locking window** | A single missed read locking a key left inside. |

For phone unlock choose **Near**,
the default since 20 Oct, to permit a stable first connection or reconnection.
Use Away → Near if that arrival behavior is inappropriate. Phone and fob
triggers are independent.

For a phone departure based on disconnection, `DISCONNECTION_CONFIRM_READS`
and `DISCONNECTION_CONFIRM_SPAN_MS` require at least two distinct fresh native reads spanning the
greater of two seconds and the configured departure dwell. An absent roster
phone follows the separate `ABSENT_PHONE_GRACE_MS` rule: a fresh radio-on read,
no Near/Transition or connected evidence and the stated monitor-generation
conditions are required. It does not replace the departing phone's own
confirmed departure.

The relock grace and keyfob quiet period apply alongside these rail defaults.
**Absence results required** (`keyFobLockSamples`, 1–3, default 1, 20 Oct)
counts completed clean Absent results, not arbitrary repeated display polls.
Unknown results, timeouts, new Present evidence and stale collectors must not
be interpreted as proof that a key is outside.

For saved-choice migration, `unlockTriggerExplicit` distinguishes a deliberately
saved phone trigger from the old default echoed by a generic save.
`keyFobLockExplicit` does the same for the fob locking window/result count.
Unmarked old defaults migrate, while deliberate saved choices remain available
in Advanced mode. Returning to normal mode applies the effective defaults.

**Fob unlock trigger** (`keyFobUnlockTrigger`, 19 Oct).

The normal-mode default is `near`: **Unlock as soon as the key is detected**.
For an eligible locked, off vehicle the first
fresh detection frame (mask `8`) can produce an arrival, with
no prior absence frame (`4`) required. The `postLockQuietMs` guard still
suppresses a lone detection in the post-lock quiet period.

The Advanced-only `away_to_near` option requires an absence frame or the
post-lock arming seed before a new detection. After an install, restart,
settings reset or remote power cycle with an already locked car, the first
detection can therefore report `reason=unarmed_detection` instead of unlocking.
The source comments cite a field observation at **19 Oct 21:18:38** for this
diagnostic. Its original log is not supplied here; this is context for the
reason code, not a new hardware reproduction.

Do not assume either mode can distinguish a key locked inside the
car from every externally detected key. That guarantee is unverified for a
particular vehicle/firmware combination. The 17 Oct note on cloud fallback
changes the actuator continuation, not the fob trigger or physical-key sensing.

The page displays old values when an Advanced custom choice is retained for
later, while normal mode runs the effective defaults. Check both the mode and
the saved/effective settings before diagnosing a trigger as ignored.

**Changing the rail set**

DiLink 5 `di5LockRails` is a validated comma-separated selection from
`typed-cabin`, `ota` and `carsvc`. The current default is
`typed-cabin,carsvc`; do not enable a rail merely because its name is accepted.
The collector must expose usable local evidence on the target vehicle.
`di5CarSvcLockMaxEventAgeSec` bounds the age of the retained car-service lock
event (60–86400 s, default 86400 s). This is separate from the freshness of the
dump/collector observation and must not be mistaken for permission to use a
stale collector.

Changing either rail setting is a deliberate choice marked by
`di5LockSettingsExplicit`. Inspect rejected/fallback setting diagnostics after
an update. Preserve Learning mode while comparing each available rail's raw
state, observation time and local door-state behavior. Do not bypass guards
or infer a successful lock from a cloud acknowledgement to compensate for a
missing rail.

## Experimental connectionless BLE signal check

On the car's local Proximity page, disable and save proximity monitoring or
save key-fob-only rules as described above, wait for the phone collector to
stop and keep Bluetooth on. The experimental BLE signal
check scans for five seconds for a user-supplied 128-bit advertised service UUID.
A phone needs an advertiser capable of broadcasting that UUID in its BLE
advertisements; merely turning Bluetooth on is not enough. Use a custom UUID
and a non-connectable advertiser if available. No pairing, GATT connection,
profile reconnect or radio enable is requested by the probe. It reports the
latest matching RSSI and the number of readings, or an unknown/unavailable
result. Wait ten seconds between scans.

This is an on-demand diagnostic, not an alternative automatic access rule.
A matching UUID does not authenticate a phone, RSSI is not a distance estimate,
and missing advertisements do not prove departure. The head unit and phone can
still reconnect independently. Background advertising, especially on iOS, and
head-unit BLE/permission support need hardware validation. No scan runs when
the button is not requested; the probe neither changes the existing settings
nor sends observations to the lock/unlock evaluator.

## Source references and validation limits

The behavior in this guide is implemented by:

- [`RemoteAccessSettings`](../app/src/main/java/com/overdrive/app/remoteaccess/RemoteAccessSettings.java): defaults, bounds, Advanced behavior and migration markers.
- [`RemoteAccessApiHandler`](../app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java): dispatch gates, confirmation jobs and cloud continuation.
- [`ProximityEvaluator`](../app/src/main/java/com/overdrive/app/remoteaccess/ProximityEvaluator.java) and [`MultiPhoneProximityPolicy`](../app/src/main/java/com/overdrive/app/remoteaccess/MultiPhoneProximityPolicy.java): confirming samples, disconnection and roster consensus.
- [`KeyFobEventEvaluator`](../app/src/main/java/com/overdrive/app/remoteaccess/KeyFobEventEvaluator.java) and [`KeyFobPresenceEvaluator`](../app/src/main/java/com/overdrive/app/remoteaccess/KeyFobPresenceEvaluator.java): fob events, absence results, freshness and revocation.
- [`DiLink5GateActuationPolicy`](../app/src/main/java/com/overdrive/app/remoteaccess/DiLink5GateActuationPolicy.java): local readback and bounded fallback policies.

Repository contract tests check that the guide stays aligned with selected
defaults and safety distinctions. They cannot validate actual locks, prevent
every radio false positive or replace supervised hardware acceptance. Do not
run commands or disclose credentials merely to diagnose a documentation test.
