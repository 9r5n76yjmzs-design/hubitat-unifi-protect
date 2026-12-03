/**
 * UniFi Protect Doorbell
 *
 * Child driver for a UniFi Protect doorbell camera. A ring is reported as button 1 pushed and a
 * package detected by the camera as button 2 pushed (the standard PushableButton capability), so
 * Rule Machine and other apps can react to them. An NFC card or fingerprint scanned at the doorbell
 * is reported in the access* attributes as recognized or unrecognized. What happens next is up to those automations:
 * this driver only reports. Created and updated by the UniFi Protect Controller driver; rings and
 * package detections and scans arrive through the UniFi Protect Event Stream device.
 *
 * @see https://github.com/9r5n76yjmzs-design/hubitat-unifi-protect
 */
import groovy.transform.Field

@Field static final String DRIVER_NAME = 'UniFi Protect Doorbell'
@Field static final String DRIVER_VERSION = '0.3.0'
@Field static final Integer RING_BUTTON = 1
@Field static final Integer PACKAGE_BUTTON = 2
@Field static final Integer NUMBER_OF_BUTTONS = 2
// How many Protect package events are remembered, so an event that is updated several times is reported once.
@Field static final Integer PACKAGE_EVENT_MEMORY = 20
// How many Protect scan events are remembered, so an event delivered twice is reported once.
@Field static final Integer ACCESS_EVENT_MEMORY = 20
// Longest name accepted from the user-name list in Preferences.
@Field static final Integer USER_NAME_MAX_LENGTH = 40

metadata {
    definition(name:DRIVER_NAME, namespace:'dailous', author:'Michael Dailous', importUrl:'https://raw.githubusercontent.com/9r5n76yjmzs-design/hubitat-unifi-protect/main/component/unifi-protect-doorbell.groovy') {
        capability 'Actuator'
        capability 'PushableButton'
        capability 'Refresh'

        attribute 'lastRing', 'string'
        attribute 'lastPackage', 'string'
        attribute 'accessEvent', 'enum', ['nfc', 'fingerprint']
        attribute 'accessResult', 'enum', ['recognized', 'unrecognized']
        attribute 'accessUserId', 'string'
        attribute 'accessUser', 'string'
        attribute 'lastAccessAt', 'string'
        attribute 'connection', 'string'
        attribute 'apiStatus', 'enum', ['unconfigured', 'ok', 'unauthorized', 'unreachable', 'error']
    }

    preferences {
        input name:'logEnable', type:'bool', title:'Enable debug logging (turns off after 30 minutes)', defaultValue:false
        input name:'accessUserNames', type:'textarea', title:'Names for recognized scans',
            description:'One per line: user ID=name. Copy the user ID from accessUserId after a scan. Unlisted users are still reported as recognized, without a name.'
        input name:'txtEnable', type:'bool', title:'Enable description text logging', defaultValue:true
    }
}

void installed() {
    log.info "${device.displayName}: Installed ${DRIVER_NAME} ${DRIVER_VERSION}"
    sendNumberOfButtons()
}

void updated() {
    log.info "${device.displayName}: Preferences saved"
    unschedule('logsOff')
    if (logEnable) runIn 1800, 'logsOff'
    sendNumberOfButtons()
    removeRetiredValues()
}

// Debug logging switches itself off after 30 minutes, so it isn't left on by accident.
void logsOff() {
    device.updateSetting 'logEnable', [value:'false', type:'bool']
    log.info "${device.displayName}: Debug logging disabled"
}

void refresh() {
    parent?.componentRefresh(device)
}

// PushableButton command: simulates a ring (button 1) or a package detection (button 2) from Hubitat,
// so automations can be tested without going to the door. Test presses are never held back.
void push(button = RING_BUTTON) {
    String pressed = "${button}"
    if (pressed == "${RING_BUTTON}") {
        sendPushed(RING_BUTTON, 'pressed in Hubitat (test)', false)
    } else if (pressed == "${PACKAGE_BUTTON}") {
        sendPushed(PACKAGE_BUTTON, 'package detection simulated in Hubitat (test)', false)
    } else {
        log.warn "${device.displayName}: only buttons ${RING_BUTTON} (ring) and ${PACKAGE_BUTTON} (package) exist"
    }
}

// Called by the controller when Protect reports a ring on this doorbell.
void parseRing(Map ring) {
    if (logEnable) log.debug "${device.displayName}: parseRing ${ring}"
    if (ring.id && ring.id == state.lastRingId) return
    state.lastRingId = ring.id
    String time = formatTime(ring.start)
    sendEvent name:'lastRing', value:time, descriptionText:"${device.displayName} lastRing is ${time}"
    sendPushed(RING_BUTTON, 'rang', true)
}

// Called by the controller when a Protect smart detection on this doorbell includes a package.
// Protect updates the same event several times, so each event ID is reported once. A hub test showed that
// Protect raises one event per package, so every new event is reported.
void parsePackage(Map detection) {
    String id = detection.id ? "${detection.id}" : null
    List<String> seen = (state.packageEventIds ?: []) as List<String>
    if (id && seen.contains(id)) return
    if (id) {
        seen << id
        state.packageEventIds = seen.takeRight(PACKAGE_EVENT_MEMORY)
    }
    String time = formatTime(detection.start)
    sendEvent name:'lastPackage', value:time, descriptionText:"${device.displayName} lastPackage is ${time}"
    sendPushed(PACKAGE_BUTTON, 'package detected', true)
}

// Called by the controller when an NFC card or fingerprint is scanned at this doorbell. The controller has
// already classified the scan: recognized means Protect named a UniFi Identity user (ulpId). Every scan is
// reported, repeats included; an event delivered twice is reported once. accessResult is sent last, so a
// rule triggered by it sees the other access attributes already updated. The user ID is never logged.
void parseAccessScan(Map scan) {
    String id = scan.id ? "${scan.id}" : null
    List<String> seen = (state.accessEventIds ?: []) as List<String>
    if (id && seen.contains(id)) return
    if (id) {
        seen << id
        state.accessEventIds = seen.takeRight(ACCESS_EVENT_MEMORY)
    }
    String method = scan.method == 'fingerprint' ? 'fingerprint' : 'nfc'
    boolean recognized = scan.recognized == true
    String userId = recognized ? "${scan.ulpId ?: ''}" : ''
    String user = userId ? (userNames()[userId] ?: '') : ''
    if (recognized && userId && !user && logEnable) log.debug "${device.displayName}: recognized ${method} scan for a user with no name in Preferences"
    String result = recognized ? 'recognized' : 'unrecognized'
    String time = formatTime(scan.start)
    sendAccess 'accessEvent', method
    sendAccess 'accessUserId', userId
    sendAccess 'accessUser', user
    sendAccess 'lastAccessAt', time
    sendAccess 'accessResult', result
    if (txtEnable) log.info "${device.displayName}: ${method} scan ${result}"
}

// Called by the controller with the latest camera values.
void parseCamera(Map values) {
    if (logEnable) log.debug "${device.displayName}: parseCamera ${values}"
    values.each { String name, value ->
        if (value == null) return
        String text = "${device.displayName} ${name} is ${value}"
        boolean changed = "${device.currentValue(name)}" != "${value}"
        sendEvent name:name, value:value, descriptionText:text
        if (changed && txtEnable && name == 'connection') log.info text
    }
    // Devices created by an earlier version report one button; correct that on the controller's next refresh.
    if ("${device.currentValue('numberOfButtons')}" != "${NUMBER_OF_BUTTONS}") sendNumberOfButtons()
}

// Called by the controller when its API status changes. While Protect can't be reached, the
// connection state is unknown. lastRing and lastPackage are kept: they record when something happened,
// not a current state.
void parseApiStatus(String value) {
    boolean changed = "${device.currentValue('apiStatus')}" != value
    String text = "${device.displayName} apiStatus is ${value}"
    sendEvent name:'apiStatus', value:value, descriptionText:text
    if (value != 'ok') clearCamera()
    if (!changed) return
    if (value != 'ok') log.warn "${text}; rings and package detections can't be received until Protect can be reached"
    else if (txtEnable) log.info text
}

// Called when the camera's state is not known: Protect can't be reached or no longer lists the camera.
void clearCamera() {
    parseCamera([connection:'unknown'])
}

private void sendNumberOfButtons() {
    sendEvent name:'numberOfButtons', value:NUMBER_OF_BUTTONS, descriptionText:"${device.displayName} numberOfButtons is ${NUMBER_OF_BUTTONS}"
}

// physical: reported by the doorbell itself; digital: a test press from Hubitat.
private void sendPushed(Integer button, String how, boolean physical) {
    String text = "${device.displayName} button ${button} was pushed (${how})"
    sendEvent name:'pushed', value:button, isStateChange:true, type:(physical ? 'physical' : 'digital'), descriptionText:text
    if (txtEnable) log.info text
}

// Every scan is a new event, even when the values repeat, so Rule Machine triggers each time.
private void sendAccess(String name, String value) {
    sendEvent name:name, value:value, isStateChange:true, descriptionText:"${device.displayName} ${name} updated"
}

// Parses the "user ID=name" lines from Preferences. Lines that don't fit are skipped; names are trimmed and
// kept to printable text so they're safe to show in dashboards.
private Map<String, String> userNames() {
    Map<String, String> names = [:]
    "${accessUserNames ?: ''}".readLines().each { String line ->
        int split = line.indexOf('=')
        if (split < 1) return
        String userId = line.substring(0, split).trim()
        String name = line.substring(split + 1).replaceAll(/[^\p{L}\p{N} .'-]/, '').trim().take(USER_NAME_MAX_LENGTH)
        if (userId ==~ /^[A-Za-z0-9-]{1,64}$/ && name) names[userId] = name
    }
    return names
}

// Doorbell 0.2.0 had a preference to ignore repeat package detections, and kept the time of the last report
// in state. Neither is used any more; both are removed when Preferences are saved.
private void removeRetiredValues() {
    device.removeSetting('packageQuietMinutes')
    state.remove('lastPackageAt')
}

// Protect gives event times in milliseconds; without one, the hub's current time is used.
private String formatTime(Object millis) {
    Long time = millis instanceof Number ? (millis as Number).longValue() : now()
    return new Date(time).format("yyyy-MM-dd'T'HH:mm:ssXXX", location.timeZone)
}
