/**
 * UniFi Protect Controller
 *
 * Parent driver for UniFi Protect using Ubiquiti's official local Integration API
 * (https://developer.ui.com/protect/). Holds the console address and API key,
 * discovers devices and creates one child device per supported device type
 * (Viewport for viewers, Doorbell for doorbell cameras, Glass Break for cameras that can recognize
 * breaking glass, and one Event Stream for live events: doorbell rings, package detections and
 * camera sound detections).
 *
 * @see https://github.com/9r5n76yjmzs-design/hubitat-unifi-protect
 */
import groovy.json.JsonOutput
import groovy.transform.Field

@Field static final String DRIVER_NAME = 'UniFi Protect Controller'
@Field static final String DRIVER_VERSION = '0.6.1'
@Field static final String NAMESPACE = 'dailous'
@Field static final String VIEWPORT_DRIVER = 'UniFi Protect Viewport'
@Field static final String DOORBELL_DRIVER = 'UniFi Protect Doorbell'
@Field static final String GLASS_BREAK_DRIVER = 'UniFi Protect Glass Break'
@Field static final String EVENT_STREAM_DRIVER = 'UniFi Protect Event Stream'
@Field static final String EVENT_STREAM_DNI = 'unifi-protect-event-stream'
@Field static final String API_BASE = '/proxy/protect/integration'
@Field static final Integer HTTP_TIMEOUT_SECONDS = 10
@Field static final String DEVICES_SOCKET_PATH = '/v1/subscribe/devices'
@Field static final String EVENTS_SOCKET_PATH = '/v1/subscribe/events'
@Field static final Integer RECONNECT_MIN_SECONDS = 5
@Field static final Integer RECONNECT_MAX_SECONDS = 300
// Protect event types the controller routes to child devices; every other event type is ignored.
@Field static final String RING_EVENT = 'ring'
@Field static final String SMART_ZONE_EVENT = 'smartDetectZone'
@Field static final String PACKAGE_DETECTION = 'package'
@Field static final String AUDIO_EVENT = 'smartAudioDetect'
@Field static final String GLASS_BREAK = 'alrmGlassBreak'
@Field static final String NFC_EVENT = 'nfcCardScanned'
@Field static final String FINGERPRINT_EVENT = 'fingerprintIdentified'
// UniFi Identity user IDs: letters, digits and hyphens (a GUID in practice), at most 64 characters.
@Field static final String ULP_ID_PATTERN = /^[A-Za-z0-9-]{1,64}$/
// A name lookup for a scan waits at most this long; the scan is then reported without a name.
@Field static final Integer USER_LOOKUP_TIMEOUT_SECONDS = 3
// A scan is used only if Protect's start time is at most this old, so a reconnect can never replay an old
// scan into a rule (for example an unlock). Scans normally arrive within a few seconds. The second limit
// allows for a small clock difference between the console and the hub.
@Field static final Long ACCESS_SCAN_MAX_AGE_MS = 30000L
@Field static final Long ACCESS_SCAN_MAX_AHEAD_MS = 30000L
@Field static final Integer USER_NAME_MAX_LENGTH = 60
// The sounds Protect 7.4 cameras can recognize (smartDetectAudioTypes); anything else in an event is dropped.
@Field static final List<String> AUDIO_TYPES = ['alrmSmoke', 'alrmCmonx', 'alrmSiren', 'alrmBabyCry', 'alrmSpeak', 'alrmBark', 'alrmBurglar', 'alrmCarHorn', 'alrmGlassBreak']
@Field static final Integer EVENT_ID_MAX_LENGTH = 64
@Field static final Map<String, String> POLL_OPTIONS = ['0':'Off', '1':'Every minute', '5':'Every 5 minutes', '15':'Every 15 minutes', '30':'Every 30 minutes']

metadata {
    definition(name:DRIVER_NAME, namespace:'dailous', author:'Michael Dailous', importUrl:'https://raw.githubusercontent.com/9r5n76yjmzs-design/hubitat-unifi-protect/main/unifi-protect-controller.groovy') {
        capability 'Initialize'
        capability 'Refresh'

        attribute 'apiStatus', 'enum', ['unconfigured', 'ok', 'unauthorized', 'unreachable', 'error']
        attribute 'applicationVersion', 'string'
        attribute 'realtime', 'enum', ['connected', 'connecting', 'disconnected', 'off']
        attribute 'eventStream', 'enum', ['connected', 'connecting', 'disconnected', 'off']
    }

    preferences {
        input name:'consoleIp', type:'text', title:'Console IP address', description:'Local IPv4 address of the UniFi console running Protect, for example 192.168.1.1. Host names are not accepted, so the API key is only ever sent to that address.', required:true
        input name:'apiKey', type:'password', title:'API key', description:'Created in UniFi Protect &rarr; Integrations', required:true
        input name:'realtimeEnable', type:'bool', title:'Real-time updates', description:'Keep a live connection to Protect so device changes show up immediately', defaultValue:true
        input name:'pollMinutes', type:'enum', title:'Refresh interval', description:'Full refresh as a safety net, also when real-time updates are on', options:POLL_OPTIONS, defaultValue:'5', required:true
        input name:'logEnable', type:'bool', title:'Enable debug logging (turns off after 30 minutes)', defaultValue:false
    }
}

// ===================================================================================================================
// Lifecycle
// ===================================================================================================================

void installed() {
    log_info "Installed ${DRIVER_NAME} ${DRIVER_VERSION}"
    setApiStatus('unconfigured')
}

void updated() {
    log_info "Preferences saved"
    unschedule()
    if (logEnable) runIn 1800, 'logsOff'
    initialize()
}

void uninstalled() {
    closeSocket()
}

void initialize() {
    unschedule('refresh')
    unschedule('restartRealtime')
    closeSocket()
    removeRetiredStates()
    if (consoleIp?.trim() && !isIPv4(consoleIp)) {
        log_error "'${consoleIp}' is not an IPv4 address (for example 192.168.1.1); not connecting"
    }
    if (!isConfigured()) {
        log_warn 'An IPv4 console address and the API key are required'
        setApiStatus('unconfigured')
        return
    }
    if (realtimeEnable != false) {
        state.reconnectSeconds = RECONNECT_MIN_SECONDS
        // Give the old connection time to report that it closed before opening the new one.
        runIn 2, 'connectSocket'
        // Backstop for connections that die without the hub noticing (see restartRealtime).
        runEvery1Hour 'restartRealtime'
    }
    switch ("${pollMinutes ?: '5'}") {
        case '1': runEvery1Minute 'refresh'; break
        case '5': runEvery5Minutes 'refresh'; break
        case '15': runEvery15Minutes 'refresh'; break
        case '30': runEvery30Minutes 'refresh'; break
        default: break
    }
    refresh()
}

void refresh() {
    if (!isConfigured()) {
        setApiStatus('unconfigured')
        return
    }
    log_debug 'Refreshing application info, liveviews, viewers and cameras ...'
    // Names of users who scanned are looked up again on their next scan, so renames and deactivations show up.
    state.remove('ulpUsers')
    apiGet '/v1/meta/info', 'handleMetaInfo'
}

void logsOff() {
    device.updateSetting 'logEnable', [value:'false', type:'bool']
    log_info 'Debug logging disabled'
}

// ===================================================================================================================
// Child device API (called by child drivers)
// ===================================================================================================================

void componentRefresh(child) {
    String cameraId = child.getDataValue('cameraId')
    if (cameraId && !isProtectId(cameraId)) {
        log_error "${child.displayName} has an invalid cameraId; not refreshing"
        return
    }
    if (cameraId) {
        apiGet "/v1/cameras/${cameraId}", 'handleCamera'
        return
    }
    String viewerId = child.getDataValue('viewerId')
    if (viewerId && !isProtectId(viewerId)) {
        log_error "${child.displayName} has an invalid viewerId; not refreshing"
        return
    }
    if (!viewerId) {
        log_warn "${child.displayName} has no viewerId; running a full refresh"
        refresh()
        return
    }
    apiGet "/v1/viewers/${viewerId}", 'handleViewer'
}

void componentSetLiveview(child, String liveview) {
    String viewerId = child.getDataValue('viewerId')
    if (!isProtectId(viewerId)) {
        log_error "${child.displayName} has no valid viewerId; cannot change liveview"
        return
    }
    Map lv = findLiveview(liveview)
    if (!lv || !isProtectId(lv.id as String)) {
        log_error "Liveview '${liveview}' not found. Available: ${liveviewNames()}"
        return
    }
    log_info "Switching ${child.displayName} to liveview '${lv.name}'"
    apiPatch "/v1/viewers/${viewerId}", [liveview:lv.id], 'handleViewer'
}

// Called by the Event Stream child for each connection attempt, so the API key stays in this device.
Map componentEventStreamTarget() {
    if (!isConfigured() || realtimeEnable == false) return null
    return [url:"wss://${consoleIp.trim()}${API_BASE}${EVENTS_SOCKET_PATH}", headers:['X-API-KEY': apiKey.trim()]]
}

// Called by the Event Stream child when its connection state changes.
void componentEventStreamStatus(String value) {
    sendState 'eventStream', value
}

// Called by the Event Stream child with each Protect event; routes it to the child it belongs to.
// Doorbell rings, package detections, NFC and fingerprint scans, and sound detections on cameras with a
// Glass Break device are used; every other event is dropped here.
void componentEvent(Map msg) {
    Map item = msg.item as Map
    switch (item?.type) {
        case RING_EVENT:
            routeRing(msg.type as String, item)
            break
        case SMART_ZONE_EVENT:
            routePackage(msg.type as String, item)
            break
        case AUDIO_EVENT:
            routeAudio(msg.type as String, item)
            break
        case NFC_EVENT:
            routeAccessScan(msg.type as String, item, 'nfc', 'nfc')
            break
        case FINGERPRINT_EVENT:
            routeAccessScan(msg.type as String, item, 'fingerprint', 'fingerprint')
            break
        default:
            logUnroutedEvent(msg.type as String, item)
    }
}

// Debug-only note of an event type the controller doesn't use yet, so you can see which types the
// console actually sends (for example nfcCardScanned or fingerprintIdentified). Only the type, the
// change and the camera ID are written, plus whether metadata carries a ulpId (yes/no). The payload
// and any identifier are never logged.
private void logUnroutedEvent(String change, Map item) {
    if (!logEnable) return
    String type = safeToken(item?.type)
    String device = isProtectId(item?.device as String) ? item.device : 'unknown'
    String text = "Unrouted event ${type} (${safeToken(change)}) from camera ${device}"
    Map meta = item?.metadata instanceof Map ? item.metadata as Map : null
    Map credential = (meta?.fingerprint ?: meta?.nfc) instanceof Map ? (meta.fingerprint ?: meta.nfc) as Map : null
    if (credential != null) text += "; ulpId ${credential.ulpId ? 'present' : 'absent'}"
    log_debug text
}

// Letters and digits only, at most 40 characters, so a value from Protect can't inject into the log.
private String safeToken(Object value) {
    String s = "${value ?: ''}".replaceAll(/[^A-Za-z0-9]/, '')
    return s ? s.take(40) : 'unknown'
}

// An NFC card or fingerprint scanned at a doorbell. The scan is recognized only when Protect gives the
// UniFi Identity user (metadata.<nfc|fingerprint>.ulpId); an unknown card or finger has none. Nothing else
// in the event is used as identity: a raw card ID can be cloned. Only 'add' has been seen on a hub, so
// other changes are logged and ignored. The ulpId and the payload are never logged.
private void routeAccessScan(String change, Map item, String method, String metadataKey) {
    String type = safeToken(item?.type)
    String camera = isProtectId(item?.device as String) ? item.device : 'unknown'
    Map meta = item?.metadata instanceof Map ? item.metadata as Map : [:]
    Map credential = meta[metadataKey] instanceof Map ? meta[metadataKey] as Map : [:]
    String ulpId = credential.ulpId ? "${credential.ulpId}" : null
    log_debug "Access scan ${type} (${safeToken(change)}) from camera ${camera}; ulpId ${ulpId ? 'present' : 'absent'}"
    if (change != 'add') {
        log_debug "Ignoring ${type} (${safeToken(change)}); only 'add' is handled"
        return
    }
    if (!(item?.start instanceof Number)) {
        log_debug "Ignoring ${type}: it has no start time, so its age can't be checked"
        return
    }
    Long age = now() - (item.start as Number).longValue()
    if (age > ACCESS_SCAN_MAX_AGE_MS || age < -ACCESS_SCAN_MAX_AHEAD_MS) {
        log_debug "Ignoring ${type}: its start time is ${age.intdiv(1000L)} seconds from now; only scans within ${ACCESS_SCAN_MAX_AGE_MS.intdiv(1000L)} seconds are used"
        return
    }
    if (camera == 'unknown') return
    def child = getChildDevice(doorbellDni(camera))
    if (!child) {
        log_debug "${type} from camera ${camera}, which has no Doorbell device; not used"
        return
    }
    if (ulpId && !(ulpId ==~ ULP_ID_PATTERN)) {
        // Protect did name a user, so the scan is still recognized, but an unexpected ID isn't passed on.
        log_warn "${type} on ${child.displayName} has a user ID in an unexpected format; reported as recognized without the ID"
        ulpId = ''
    }
    Map scan = [id:eventKey(item.id), method:method, recognized:(ulpId != null), ulpId:(ulpId ?: ''),
                start:item.start, user:'']
    Map known = ulpId ? (state.ulpUsers ?: [:])[ulpId] as Map : null
    if (!ulpId || known != null) {
        deliverAccessScan(camera, scan, known)
        return
    }
    // First scan by this user since the last Refresh: look the name up, then report. Recognition doesn't
    // depend on the answer; a failed or slow lookup reports the scan without a name.
    log_debug "Looking up the user for a ${method} scan on ${child.displayName}"
    Map params = requestParams("/v1/ulp-users/${ulpId}") + [timeout:USER_LOOKUP_TIMEOUT_SECONDS]
    asynchttpGet 'handleUlpUser', params, [camera:camera, scan:scan]
}

// Answer to a user lookup started by a scan. Only the full name and status are kept, in state.ulpUsers,
// until the next Refresh. The scan is reported whatever the answer.
void handleUlpUser(response, Map data) {
    Map scan = data.scan as Map
    Map user = null
    Integer status = null
    try { status = response.getStatus() } catch (ignored) { }
    if (!response.hasError() && status == 200) {
        Map json = null
        try { json = response.getJson() as Map } catch (ignored) { }
        if (json && "${json.id}" == scan.ulpId) {
            String name = "${json.fullName ?: ''}".replaceAll(/[^\p{L}\p{N} .'-]/, '').trim().take(USER_NAME_MAX_LENGTH)
            user = [name:name, status:(json.status == 'DEACTIVATED' ? 'DEACTIVATED' : 'ACTIVE')]
            Map users = (state.ulpUsers ?: [:]) as Map
            users[scan.ulpId as String] = user
            state.ulpUsers = users
        } else {
            log_debug 'User lookup answered without the expected user; reporting the scan without a name'
        }
    } else {
        log_debug "User lookup failed (${status == null ? 'no answer in time' : "HTTP ${status}"}); reporting the scan without a name"
    }
    deliverAccessScan(data.camera as String, scan, user)
}

private void deliverAccessScan(String camera, Map scan, Map user) {
    def child = getChildDevice(doorbellDni(camera))
    if (!child) return
    if (user?.status == 'DEACTIVATED') log_warn "Recognized ${scan.method} scan on ${child.displayName} by a user who is deactivated in UniFi"
    child.parseAccessScan(scan + [user:(user?.name ?: '')])
}

private void routeRing(String change, Map item) {
    log_debug "Ring event ${change}: ${item}"
    if (change != 'add' || !isProtectId(item.device as String)) return
    def child = getChildDevice(doorbellDni(item.device as String))
    if (child) {
        child.parseRing(item)
    } else {
        log_info "Ring from camera ${item.device}, which has no Doorbell device; run Refresh on the controller"
    }
}

// A smart detection in a camera zone. Protect sends the event when it starts ('add') and again as it changes
// or ends ('update'), and "package" can be in the list of detected types from the start or be added later, so
// both are checked. Only cameras that have a Doorbell device are of interest; the Doorbell reports each
// Protect event once. Only the fields needed are passed on, and the payload is never logged.
private void routePackage(String change, Map item) {
    if (!(change in ['add', 'update']) || !(item.smartDetectTypes instanceof List)) return
    if (!item.smartDetectTypes.any { "${it}" == PACKAGE_DETECTION }) return
    if (!isProtectId(item.device as String)) return
    def child = getChildDevice(doorbellDni(item.device as String))
    if (!child) {
        log_debug "Package detection (${change}) from camera ${item.device}, which has no Doorbell device; not used"
        return
    }
    String eventId = eventKey(item.id)
    log_debug "Package detection (${change}) on ${child.displayName}, event ${eventId ?: 'without an ID'}"
    child.parsePackage([id:eventId, start:(item.start instanceof Number ? item.start : null)])
}

// A sound the camera recognized (glass break, smoke alarm, dog bark, ...). Protect sends the event when it
// starts ('add') and again as it changes or ends ('update', with 'end' set). Only cameras that have a
// Glass Break device are of interest; that device reports each Protect event once. Only known sound names
// and the fields needed are passed on, and the payload is never logged.
private void routeAudio(String change, Map item) {
    if (!(change in ['add', 'update']) || !isProtectId(item.device as String)) return
    def child = getChildDevice(glassBreakDni(item.device as String))
    if (!child) {
        log_debug "Sound detection (${change}) from camera ${item.device}, which has no Glass Break device; not used"
        return
    }
    List<String> types = item.smartDetectTypes instanceof List ? (item.smartDetectTypes as List).collect { it as String }.findAll { it in AUDIO_TYPES } : []
    boolean ended = item.end instanceof Number
    if (!types && !ended) return
    String eventId = eventKey(item.id)
    log_debug "Sound detection (${change}) on ${child.displayName}: ${types}, event ${eventId ?: 'without an ID'}"
    child.parseAudio([id:eventId, types:types, start:(item.start instanceof Number ? item.start : null), ended:ended])
}

// ===================================================================================================================
// Real-time updates (WebSocket GET /v1/subscribe/devices)
// ===================================================================================================================

void connectSocket() {
    if (!isConfigured() || realtimeEnable == false) return
    state.socketWanted = true
    sendState 'realtime', 'connecting'
    log_debug "Connecting to ${DEVICES_SOCKET_PATH} ..."
    try {
        // The console's certificate is self-signed and Hubitat can't pin it, so it isn't verified. See SECURITY.md.
        interfaces.webSocket.connect("wss://${consoleIp.trim()}${API_BASE}${DEVICES_SOCKET_PATH}",
            headers: ['X-API-KEY': apiKey.trim()], ignoreSSLIssues: true, pingInterval: 30)
    } catch (e) {
        log_error "Could not open the real-time connection: ${e.message}"
        socketLost()
    }
}

// Reopens both real-time connections: this one and the Event Stream's. A console reboot can leave a connection
// that the hub still reports as open but that delivers nothing, so rings are lost (#18). This runs when Protect
// becomes reachable again after an outage, and hourly as a backstop for restarts that polling doesn't see.
// The Event Stream is restarted by refresh() once this connection opens (handleCameras -> updateEventStream).
void restartRealtime() {
    if (!isConfigured() || realtimeEnable == false) return
    log_info 'Reopening the real-time connections'
    closeSocket()
    state.reconnectSeconds = RECONNECT_MIN_SECONDS
    // Give the old connection time to report that it closed before opening the new one.
    runIn 2, 'connectSocket'
}

void reconnectSocket() {
    if (!state.socketWanted || device.currentValue('realtime', true) == 'connected') return
    connectSocket()
}

// Called by the hub with connection status messages, e.g. "status: open", "status: closing", "failure: ...".
void webSocketStatus(String message) {
    log_debug "Real-time connection status: ${message}"
    if (!state.socketWanted) return
    if (message?.startsWith('status: open')) {
        state.reconnectSeconds = RECONNECT_MIN_SECONDS
        sendState 'realtime', 'connected'
        log_info 'Real-time updates connected'
        // Catch up on anything that changed while the connection was down.
        refresh()
    } else if (message?.startsWith('status: closing') || message?.startsWith('failure:')) {
        if (message.startsWith('failure:')) log_warn "Real-time connection failed: ${message.substring(8).trim()}"
        socketLost()
    }
}

// Called by the hub with each WebSocket message.
void parse(String message) {
    Map msg
    try {
        msg = parseJson(message) as Map
    } catch (e) {
        log_debug "Ignoring a real-time message that is not JSON"
        return
    }
    Map item = msg?.item as Map
    if (item?.modelKey == 'camera') {
        parseCameraMessage(msg.type as String, item)
        return
    }
    if (item?.modelKey != 'viewer') return
    log_debug "Real-time viewer ${msg.type}: ${item}"
    List<String> ids = protectIds(item.id)
    switch (msg.type) {
        case 'add':
            log_info 'Protect reported a new viewer; refreshing'
            refresh()
            break
        case 'update':
            ids.each { String id ->
                def child = getChildDevice(viewportDni(id))
                if (child) child.parseViewport(viewportValues(item, false))
            }
            if (item.containsKey('liveview') && item.liveview && !findLiveview(item.liveview as String)) {
                log_debug 'Viewer shows a liveview Hubitat does not know yet; refreshing liveviews'
                refresh()
            }
            break
        case 'remove':
            ids.each { String id ->
                def child = getChildDevice(viewportDni(id))
                if (!child) return
                log_warn "${child.displayName} was removed from Protect; leaving the device in place"
                child.clearViewport()
            }
            break
    }
}

// Real-time camera messages. Only cameras with a Doorbell or Glass Break device are of interest; other cameras are ignored.
private void parseCameraMessage(String type, Map item) {
    List<String> ids = protectIds(item.id)
    switch (type) {
        case 'add':
            if (isDoorbell(item) || supportsGlassBreak(item)) {
                log_info 'Protect reported a new doorbell or glass-break camera; refreshing'
                refresh()
            }
            break
        case 'update':
            Map values = item.containsKey('state') ? [connection:plainText(item.state as String) ?: 'unknown'] : [:]
            ids.each { String id ->
                if (values) getChildDevice(doorbellDni(id))?.parseCamera(values)
                def glass = getChildDevice(glassBreakDni(id))
                Map glassValues = values + audioValues(item)
                if (glass && glassValues) glass.parseCamera(glassValues)
            }
            break
        case 'remove':
            ids.each { String id ->
                [getChildDevice(doorbellDni(id)), getChildDevice(glassBreakDni(id))].findAll { it }.each { child ->
                    log_warn "${child.displayName} was removed from Protect; leaving the device in place"
                    child.clearCamera()
                }
            }
            break
    }
}

// Removes values of attributes that earlier versions of this driver declared, so they no longer
// show under Current States. Liveview details now live only on the child devices that use them.
private void removeRetiredStates() {
    ['liveviews', 'defaultLiveview'].each { String name ->
        try { device.deleteCurrentState(name) } catch (ignored) { }
    }
}

private void closeSocket() {
    state.socketWanted = false
    unschedule('connectSocket')
    unschedule('reconnectSocket')
    try { interfaces.webSocket.close() } catch (ignored) { }
    sendState 'realtime', 'off'
    getChildDevice(EVENT_STREAM_DNI)?.stopStream()
}

private void socketLost() {
    sendState 'realtime', 'disconnected'
    // Check right away whether Protect itself is still reachable, so children are cleared if it isn't.
    refresh()
    Integer delay = (state.reconnectSeconds ?: RECONNECT_MIN_SECONDS) as Integer
    state.reconnectSeconds = Math.min(delay * 2, RECONNECT_MAX_SECONDS)
    log_info "Reconnecting real-time updates in ${delay} seconds"
    runIn delay, 'reconnectSocket'
}

// ===================================================================================================================
// Response handlers
// ===================================================================================================================

void handleMetaInfo(response, Map data) {
    Object json = apiResult(response, 'GET /v1/meta/info')
    if (json == null) return
    if (json.applicationVersion) sendState 'applicationVersion', json.applicationVersion as String
    apiGet '/v1/liveviews', 'handleLiveviews'
}

void handleLiveviews(response, Map data) {
    Object json = apiResult(response, 'GET /v1/liveviews')
    if (!(json instanceof List)) return
    List<Map> liveviews = json.findAll { isProtectId(it.id as String) }.collect { [id:it.id as String, name:plainText(it.name as String) ?: (it.id as String), isDefault:it.isDefault == true] }
    state.liveviews = liveviews
    log_debug "Found ${liveviews.size()} liveview(s): ${liveviewNames()}"
    apiGet '/v1/viewers', 'handleViewers'
}

void handleViewers(response, Map data) {
    Object json = apiResult(response, 'GET /v1/viewers')
    if (!(json instanceof List)) return
    log_debug "Found ${json.size()} viewer(s)"
    Set<String> seen = [] as Set
    json.findAll { isProtectId(it.id as String) }.each { Map viewer ->
        seen << viewportDni(viewer.id as String)
        updateViewportChild(viewer, true)
    }
    getChildDevices().findAll { it.deviceNetworkId.startsWith('unifi-protect-viewport-') && !seen.contains(it.deviceNetworkId) }.each {
        log_warn "${it.displayName} is no longer reported by Protect; leaving the device in place"
        it.clearViewport()
    }
    apiGet '/v1/cameras', 'handleCameras'
}

void handleCameras(response, Map data) {
    Object json = apiResult(response, 'GET /v1/cameras')
    if (!(json instanceof List)) return
    List<Map> doorbells = json.findAll { isDoorbell(it as Map) && isProtectId(it.id as String) }
    log_debug "Found ${json.size()} camera(s), ${doorbells.size()} doorbell(s)"
    Set<String> seen = [] as Set
    doorbells.each { Map camera ->
        seen << doorbellDni(camera.id as String)
        updateDoorbellChild(camera, true)
    }
    List<Map> glassCameras = json.findAll { supportsGlassBreak(it as Map) && isProtectId(it.id as String) }
    log_debug "${glassCameras.size()} camera(s) can recognize breaking glass"
    glassCameras.each { Map camera ->
        seen << glassBreakDni(camera.id as String)
        updateGlassBreakChild(camera, true)
    }
    getChildDevices().findAll { (it.deviceNetworkId.startsWith('unifi-protect-doorbell-') || it.deviceNetworkId.startsWith('unifi-protect-glassbreak-')) && !seen.contains(it.deviceNetworkId) }.each {
        log_warn "${it.displayName} is no longer reported by Protect; leaving the device in place"
        it.clearCamera()
    }
    updateEventStream(!doorbells.isEmpty() || !glassCameras.isEmpty())
}

// One camera, re-read for a child's Refresh. Updates whichever of its devices exist.
void handleCamera(response, Map data) {
    Object json = apiResult(response, 'camera request')
    if (!(json instanceof Map) || !isProtectId(json.id as String)) return
    String id = json.id as String
    if (getChildDevice(doorbellDni(id))) updateDoorbellChild(json as Map, false)
    if (getChildDevice(glassBreakDni(id))) updateGlassBreakChild(json as Map, false)
}

void handleViewer(response, Map data) {
    Object json = apiResult(response, 'viewer request')
    if (!(json instanceof Map) || !isProtectId(json.id as String)) return
    updateViewportChild(json as Map, false)
}

// ===================================================================================================================
// Helpers
// ===================================================================================================================

private void updateViewportChild(Map viewer, boolean create) {
    String dni = viewportDni(viewer.id as String)
    String name = plainText(viewer.name as String)
    def child = getChildDevice(dni)
    if (!child && create) {
        try {
            child = addChildDevice(NAMESPACE, VIEWPORT_DRIVER, dni, [name:name ?: 'UniFi Protect Viewport', label:name, isComponent:false])
            log_info "Created Viewport device '${name}'"
        } catch (e) {
            log_error "Could not create Viewport device '${name}'. Is the '${VIEWPORT_DRIVER}' driver installed? ${e.message}"
            return
        }
    }
    if (!child) {
        log_warn "No Viewport device for viewer ${viewer.id}; run Refresh on the controller"
        return
    }
    child.updateDataValue 'viewerId', viewer.id as String
    if (viewer.type) child.updateDataValue 'type', plainText(viewer.type as String)

    child.parseViewport(viewportValues(viewer, true))
}

private void updateDoorbellChild(Map camera, boolean create) {
    String dni = doorbellDni(camera.id as String)
    String name = plainText(camera.name as String)
    def child = getChildDevice(dni)
    if (!child && create) {
        try {
            child = addChildDevice(NAMESPACE, DOORBELL_DRIVER, dni, [name:name ?: 'UniFi Protect Doorbell', label:name, isComponent:false])
            log_info "Created Doorbell device '${name}'"
        } catch (e) {
            log_error "Could not create Doorbell device '${name}'. Is the '${DOORBELL_DRIVER}' driver installed? ${e.message}"
            return
        }
    }
    if (!child) {
        log_warn "No Doorbell device for camera ${camera.id}; run Refresh on the controller"
        return
    }
    child.updateDataValue 'cameraId', camera.id as String
    if (camera.type) child.updateDataValue 'type', plainText(camera.type as String)
    child.parseCamera([connection:plainText(camera.state as String) ?: 'unknown', apiStatus:'ok'])
}

private void updateGlassBreakChild(Map camera, boolean create) {
    String dni = glassBreakDni(camera.id as String)
    String name = plainText(camera.name as String)
    String label = name ? "${name} Glass Break" : 'UniFi Protect Glass Break'
    def child = getChildDevice(dni)
    if (!child && create) {
        try {
            child = addChildDevice(NAMESPACE, GLASS_BREAK_DRIVER, dni, [name:GLASS_BREAK_DRIVER, label:label, isComponent:false])
            log_info "Created Glass Break device '${label}'"
        } catch (e) {
            log_error "Could not create Glass Break device '${label}'. Is the '${GLASS_BREAK_DRIVER}' driver installed? ${e.message}"
            return
        }
    }
    if (!child) {
        log_warn "No Glass Break device for camera ${camera.id}; run Refresh on the controller"
        return
    }
    child.updateDataValue 'cameraId', camera.id as String
    if (camera.type) child.updateDataValue 'type', plainText(camera.type as String)
    child.parseCamera([connection:plainText(camera.state as String) ?: 'unknown', apiStatus:'ok'] + audioValues(camera))
}

// The camera's sound detections: which it supports (featureFlags) and which are turned on in Protect
// (smartDetectSettings), as lists of Protect's names. Only lists present in the message are returned.
private Map audioValues(Map camera) {
    Map values = [:]
    List<String> supported = audioList((camera.featureFlags instanceof Map) ? camera.featureFlags.smartDetectAudioTypes : null)
    List<String> enabled = audioList((camera.smartDetectSettings instanceof Map) ? camera.smartDetectSettings.audioTypes : null)
    if (supported != null) values.audioDetectionsSupported = supported
    if (enabled != null) {
        values.audioDetectionsOn = enabled
        values.glassBreakDetection = enabled.contains(GLASS_BREAK) ? 'on' : 'off'
    }
    return values
}

private static List<String> audioList(Object value) {
    return value instanceof List ? (value as List).collect { it as String }.findAll { it in AUDIO_TYPES } : null
}

private static boolean supportsGlassBreak(Map camera) {
    Object types = (camera?.featureFlags instanceof Map) ? camera.featureFlags.smartDetectAudioTypes : null
    return types instanceof List && (types as List).any { "${it}" == GLASS_BREAK }
}

private static String glassBreakDni(String id) {
    return "unifi-protect-glassbreak-${id}"
}

// Keeps the one events connection open while it is needed: real-time updates on and at least one doorbell
// or Glass Break device.
private void updateEventStream(boolean needed) {
    def stream = getChildDevice(EVENT_STREAM_DNI)
    if (!needed || realtimeEnable == false) {
        if (stream && stream.currentValue('stream', true) != 'off') stream.stopStream()
        return
    }
    if (!stream) {
        try {
            stream = addChildDevice(NAMESPACE, EVENT_STREAM_DRIVER, EVENT_STREAM_DNI, [name:EVENT_STREAM_DRIVER, label:"${device.displayName} Event Stream", isComponent:true])
            log_info 'Created the Event Stream device'
        } catch (e) {
            log_error "Could not create the Event Stream device. Is the '${EVENT_STREAM_DRIVER}' driver installed? Rings and glass breaks can't be received without it. ${e.message}"
            return
        }
    }
    if (stream.currentValue('stream', true) == 'off') stream.startStream()
}

// Protect has no doorbell flag; doorbell models carry "Doorbell" in their model name (e.g. "UVC G4 Doorbell Pro").
private static boolean isDoorbell(Map camera) {
    return "${camera?.type}".toLowerCase().contains('doorbell')
}

private static String doorbellDni(String id) {
    return "unifi-protect-doorbell-${id}"
}

// Maps a Protect viewer to Viewport attribute values. A full viewer (from a REST read) gives every value;
// a partial one (from a real-time update) gives only the values present in the message.
private Map viewportValues(Map viewer, boolean full) {
    Map values = [:]
    if (full || viewer.containsKey('liveview')) {
        Map current = findLiveview(viewer.liveview as String)
        String liveviewId = plainText(viewer.liveview as String)
        values.liveview = current?.name ?: (liveviewId ? "unknown (${liveviewId})" : 'none')
        values.liveviewId = liveviewId ?: 'none'
    }
    if (full || viewer.containsKey('state')) values.connection = plainText(viewer.state as String) ?: 'unknown'
    if (full) {
        values.liveviews = JsonOutput.toJson(liveviewNames())
        values.defaultLiveview = liveviewsState().find { it.isDefault }?.name ?: 'none'
        values.apiStatus = 'ok'
    }
    return values
}

private Map findLiveview(String nameOrId) {
    if (!nameOrId) return null
    List<Map> liveviews = liveviewsState()
    return liveviews.find { it.id == nameOrId } ?:
        liveviews.find { it.name == nameOrId } ?:
        liveviews.find { "${it.name}".equalsIgnoreCase(nameOrId.trim()) }
}

private List<Map> liveviewsState() {
    return (state.liveviews ?: []) as List<Map>
}

private List<String> liveviewNames() {
    return liveviewsState().collect { it.name as String }
}

private static String viewportDni(String id) {
    return "unifi-protect-viewport-${id}"
}

private boolean isConfigured() {
    return isIPv4(consoleIp) && apiKey?.trim()
}

// Only a plain dotted IPv4 address: no host names, ports, paths or user info, so the API key can't be sent elsewhere.
private static boolean isIPv4(String value) {
    return value != null && value.trim() ==~ /^((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$/
}

// Protect object IDs are 24 hexadecimal characters. Anything else is rejected before it is put into a URL.
private static boolean isProtectId(String value) {
    return value != null && value ==~ /^[0-9a-fA-F]{24}$/
}

private static List<String> protectIds(Object id) {
    return (id instanceof List ? id : [id]).collect { it as String }.findAll { isProtectId(it) }
}

// Event IDs are only compared and kept in state, never put into a URL. They are still cut to a plain, bounded
// form (letters, digits and dashes) so nothing unexpected from the feed is stored.
private static String eventKey(Object id) {
    if (!(id instanceof String)) return null
    String key = id.replaceAll(/[^0-9A-Za-z-]/, '')
    return key ? key.take(EVENT_ID_MAX_LENGTH) : null
}

// Removes angle brackets from text that comes from Protect (names, states), so it can't add markup to the hub's pages.
private static String plainText(String value) {
    return value == null ? null : value.replaceAll(/[<>]/, '')
}

// The console's certificate is self-signed and Hubitat can't pin it, so it isn't verified. See SECURITY.md.
private Map requestParams(String path) {
    return [
        uri: "https://${consoleIp.trim()}${API_BASE}${path}",
        headers: ['X-API-KEY': apiKey.trim(), Accept:'application/json'],
        contentType: 'application/json',
        timeout: HTTP_TIMEOUT_SECONDS,
        ignoreSSLIssues: true
    ]
}

private void apiGet(String path, String callback) {
    log_debug "GET ${path}"
    asynchttpGet callback, requestParams(path), [path:path]
}

private void apiPatch(String path, Map body, String callback) {
    log_debug "PATCH ${path} ${JsonOutput.toJson(body)}"
    Map params = requestParams(path) + [requestContentType:'application/json', body:body]
    asynchttpPatch callback, params, [path:path]
}

// Returns the parsed JSON body, or null after logging the failure and updating apiStatus.
// Never logs request headers, so the API key stays out of the logs.
private Object apiResult(response, String what) {
    Integer status = null
    try { status = response.getStatus() } catch (ignored) { }
    if (response.hasError()) {
        String message = null
        String body = null
        try { message = response.getErrorMessage() } catch (ignored) { }
        try { body = response.getErrorData() } catch (ignored) { }
        if (status == 401 || status == 403) {
            setApiStatus('unauthorized')
            log_error "${what}: API key rejected (HTTP ${status}). Check the key in Preferences."
        } else if (status == null || status == 408) {
            setApiStatus('unreachable')
            log_error "${what}: console unreachable (${message ?: 'no response'})"
        } else {
            setApiStatus('error')
            log_error "${what}: HTTP ${status} ${message ?: ''} ${body ?: ''}"
        }
        return null
    }
    Object json
    try {
        json = response.getJson()
    } catch (e) {
        setApiStatus('error')
        log_error "${what}: response was not valid JSON (HTTP ${status})"
        return null
    }
    setApiStatus('ok')
    return json
}

// Updates apiStatus and, when it changes, pushes it to every child device so children
// show when the controller can no longer reach Protect (for example, a revoked API key).
private void setApiStatus(String value) {
    String previous = "${device.currentValue('apiStatus', true)}"
    boolean changed = previous != value
    sendState 'apiStatus', value
    if (!changed) return
    if (value == 'ok') log_info 'API status is ok'
    getChildDevices().findAll { it.deviceNetworkId != EVENT_STREAM_DNI }.each { child ->
        try {
            child.parseApiStatus(value)
        } catch (e) {
            log_debug "${child.displayName} does not accept apiStatus updates: ${e.message}"
        }
    }
    // Protect is back after an outage, usually a console reboot: the open connections can't be trusted.
    if (value == 'ok' && previous in ['unreachable', 'error']) restartRealtime()
}

// Sends an attribute event with a description, as Hubitat shows in the device's Events list.
private void sendState(String name, String value) {
    sendEvent name:name, value:value, descriptionText:"${device.displayName} ${name} is ${value}"
}

private void log_debug(String message) {
    if (logEnable) log.debug "${device.displayName}: ${message}"
}

private void log_info(String message) {
    log.info "${device.displayName}: ${message}"
}

private void log_warn(String message) {
    log.warn "${device.displayName}: ${message}"
}

private void log_error(String message) {
    log.error "${device.displayName}: ${message}"
}
