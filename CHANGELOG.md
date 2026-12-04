# UniFi Protect - Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Each driver carries its own version; the package version follows the controller.

## [Unreleased]
Controller 0.6.1, Doorbell 0.4.0, Glass Break 0.1.0. Package detection (controller 0.4.0, Doorbell 0.2.0), glass break, the reconnect fix (controller 0.5.1), unrouted-event logging (controller 0.5.2) and NFC and fingerprint scans (Doorbell 0.3.0, with an unlock rule on a Z-Wave lock) have been tested on a hub; scan buttons (Doorbell 0.4.0) are not yet tested on a hub.

### Added
- Doorbell scan buttons: a recognized NFC or fingerprint scan pushes button 3 and an unrecognized one pushes button 4, after the `access*` attributes are updated, so Rule Machine's standard Button Device trigger can be used instead of a Custom Attribute trigger. `numberOfButtons` is now 4. Push with button 4 simulates an unrecognized scan; Push with button 3 is refused, because a rule may unlock a door on it and Push can be run by dashboards and Maker API (#21).
- NFC and fingerprint scans at a doorbell (`nfcCardScanned`, `fingerprintIdentified`): every scan sets `accessEvent` (`nfc`/`fingerprint`), `accessResult` (`recognized`/`unrecognized`), `accessUserId`, `accessUser` and `lastAccessAt` on the Doorbell, repeats included. A scan is recognized only when Protect gives a UniFi Identity user (`ulpId`). `accessUser` is the user's full name from Protect, looked up on the user's first scan and remembered until the controller's next Refresh; a failed or slow lookup (over 3 seconds) reports the scan without a name. A scan by a user deactivated in UniFi logs a warning. Only `add` events are used, and only when Protect's start time is at most 30 seconds old (and no more than 30 seconds ahead of the hub's clock), so a reconnect can't replay an old scan; a scan without a start time is ignored. User IDs and names are never logged (#21).
- UniFi Protect Glass Break driver: one device per camera that can recognize breaking glass. A glass break heard by the camera sets `shock` to `detected` (standard ShockSensor capability), so Hubitat Safety Monitor can use it for intrusion alerts; `shock` returns to `clear` when Protect says the sound ended, or after a fallback time set in Preferences (1 minute by default). Each Protect event is reported once. Test Glass Break simulates one.
- The Glass Break device shows which sounds the camera can recognize (`audioDetectionsSupported`), which are turned on in Protect (`audioDetectionsOn`, `glassBreakDetection`), and the last sound it recognized of any kind (`lastAudioDetection`, `lastAudioDetectionTime`).
- Package detection on doorbell cameras: a Protect smart detection that includes a package is reported as button 2 pushed on the Doorbell, with `lastPackage`. Each Protect event is reported once. Push with button 2 simulates a detection.

### Fixed
- Rings and glass breaks could stop arriving after a console reboot, while the controller and Event Stream still showed `connected` (#18). The controller now reopens both real-time connections when Protect becomes reachable again after an outage, and hourly as a backstop.

### Changed
- NFC and fingerprint events are no longer logged as unrouted; the debug line now reads `Access scan …` with the camera and whether a `ulpId` is present.
- With debug logging on, the controller now logs the type of each Protect event it doesn't use yet (for example `fingerprintIdentified` or `nfcCardScanned`), with the camera ID and, for fingerprint and NFC events, whether a `ulpId` is present. The payload and identifiers are never logged (#21).
- The Event Stream is created and kept open when there is a doorbell or a Glass Break device.
- The Doorbell reports two buttons (`numberOfButtons` 2). Button 1 is still the ring.

### Removed
- Doorbell 0.2.1: the preference to ignore repeat package detections. A hub test showed Protect raises one event per package, so it was never needed. Saving the Doorbell's Preferences clears the old setting.

## [0.3.1] - 2026-11-11
First packaged release (Hubitat Package Manager).

### Added
- `SECURITY.md` with the secure coding standard, and CI that runs a security check and a Groovy parse check on every pull request.
- Package manifest for Hubitat Package Manager.

### Changed
- The console address must be a plain IPv4 address; host names are no longer accepted, so the API key can't be sent to another host.
- Controller debug logging defaults to off. Viewport (0.1.2), Doorbell (0.1.1) and Event Stream (0.1.1) switch debug logging off after 30 minutes.

### Security
- Protect object IDs are checked before they are used in request URLs or to create child devices.
- Angle brackets are removed from Protect-supplied names and states before they are shown on the hub.

## [0.3.0] - 2026-11-05
### Added
- UniFi Protect Doorbell driver: each ring is reported as button 1 pushed (PushableButton), with `lastRing`; Push simulates a ring.
- UniFi Protect Event Stream driver: one shared connection to Protect's events feed, created automatically when there is a doorbell.

## [0.2.0] - 2026-11-05
### Added
- Real-time viewer updates over Protect's devices WebSocket, with reconnect back-off (5 seconds to 5 minutes) and a catch-up refresh on reconnect.

### Changed
- Liveview details are kept only on the child devices that use them.
- Commands and attributes follow Hubitat's documented driver format.

## [0.1.0] - 2026-11-05
### Added
- UniFi Protect Controller driver on the official local Protect Integration API (API key authentication).
- UniFi Protect Viewport driver: current liveview, liveview list and Set Liveview.
- Viewport values are cleared while Protect can't be reached, so they never show a stale state.
