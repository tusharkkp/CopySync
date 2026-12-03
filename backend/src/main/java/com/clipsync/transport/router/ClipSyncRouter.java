package com.clipsync.transport.router;

import com.amazonaws.services.lambda.runtime.events.APIGatewayV2WebSocketEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2WebSocketResponse;
import com.clipsync.connection.Connection;
import com.clipsync.connection.ConnectionRepository;
import com.clipsync.device.Device;
import com.clipsync.device.DeviceRole;
import com.clipsync.device.DeviceStatus;
import com.clipsync.device.DeviceRepository;
import com.clipsync.pairing.PairingService;
import com.clipsync.session.Session;
import com.clipsync.session.SessionRepository;
import com.clipsync.session.SessionStatus;
import com.clipsync.session.StorageMode;
import com.clipsync.storage.ClipboardRepository;
import com.clipsync.storage.ClipboardSnapshot;
import com.clipsync.transport.dto.WebSocketFrame;
import com.clipsync.transport.dto.WebSocketResponse;
import com.clipsync.discovery.InMemoryIpDiscoveryRepository;
import com.clipsync.discovery.IpDiscoveryRecord;
import com.clipsync.discovery.IpDiscoveryRepository;
import com.clipsync.transport.sender.WebSocketSender;
import com.clipsync.transport.validation.FrameValidator;
import com.clipsync.transport.validation.ProtocolErrorCode;
import com.clipsync.transport.validation.ValidationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class ClipSyncRouter {

    private final SessionRepository sessionRepository;
    private final DeviceRepository deviceRepository;
    private final ConnectionRepository connectionRepository;
    private final PairingService pairingService;
    private final ClipboardRepository clipboardRepository;
    private final WebSocketSender webSocketSender;
    private final FrameValidator frameValidator;
    private final ObjectMapper objectMapper;
    private final IpDiscoveryRepository ipDiscoveryRepository;
    private final SecureRandom secureRandom = new SecureRandom();

    public ClipSyncRouter(
        SessionRepository sessionRepository,
        DeviceRepository deviceRepository,
        ConnectionRepository connectionRepository,
        PairingService pairingService,
        ClipboardRepository clipboardRepository,
        WebSocketSender webSocketSender,
        FrameValidator frameValidator,
        ObjectMapper objectMapper
    ) {
        this(
            sessionRepository,
            deviceRepository,
            connectionRepository,
            pairingService,
            clipboardRepository,
            webSocketSender,
            frameValidator,
            objectMapper,
            new InMemoryIpDiscoveryRepository()
        );
    }

    public ClipSyncRouter(
        SessionRepository sessionRepository,
        DeviceRepository deviceRepository,
        ConnectionRepository connectionRepository,
        PairingService pairingService,
        ClipboardRepository clipboardRepository,
        WebSocketSender webSocketSender,
        FrameValidator frameValidator,
        ObjectMapper objectMapper,
        IpDiscoveryRepository ipDiscoveryRepository
    ) {
        this.sessionRepository = sessionRepository;
        this.deviceRepository = deviceRepository;
        this.connectionRepository = connectionRepository;
        this.pairingService = pairingService;
        this.clipboardRepository = clipboardRepository;
        this.webSocketSender = webSocketSender;
        this.frameValidator = frameValidator;
        this.objectMapper = objectMapper;
        this.ipDiscoveryRepository = ipDiscoveryRepository;
    }

    public APIGatewayV2WebSocketResponse handle(APIGatewayV2WebSocketEvent event) {
        String routeKey = (event.getRequestContext() != null) ? event.getRequestContext().getRouteKey() : null;
        String connectionId = (event.getRequestContext() != null) ? event.getRequestContext().getConnectionId() : null;

        if (routeKey == null) {
            routeKey = "$default";
        }

        try {
            String sourceIp = extractSourceIp(event);
            switch (routeKey) {
                case "$connect":
                    return handleConnect(connectionId);
                case "$disconnect":
                    return handleDisconnect(connectionId);
                case "$default":
                default:
                    return handleFrame(connectionId, event.getBody(), sourceIp);
            }
        } catch (ValidationException ve) {
            return buildErrorResponse(400, "unknown", null, ve.getErrorCode(), ve.getMessage());
        } catch (Exception e) {
            return buildErrorResponse(500, "unknown", null, ProtocolErrorCode.INTERNAL_SERVER_ERROR, "An internal error occurred");
        }
    }

    private APIGatewayV2WebSocketResponse handleConnect(String connectionId) {
        if (connectionId != null) {
            long ttl = Instant.now().getEpochSecond() + (2 * 3600); // 2-hour TTL
            Connection conn = new Connection(connectionId, "UNBOUND", "UNBOUND", Instant.now(), ttl);
            connectionRepository.save(conn);
        }
        APIGatewayV2WebSocketResponse resp = new APIGatewayV2WebSocketResponse();
        resp.setStatusCode(200);
        return resp;
    }

    private APIGatewayV2WebSocketResponse handleDisconnect(String connectionId) {
        if (connectionId != null) {
            connectionRepository.remove(connectionId);
        }
        APIGatewayV2WebSocketResponse resp = new APIGatewayV2WebSocketResponse();
        resp.setStatusCode(200);
        return resp;
    }

    private APIGatewayV2WebSocketResponse handleFrame(String connectionId, String body, String sourceIp) {
        WebSocketFrame frame = frameValidator.validateJson(body);

        return switch (frame.action()) {
            case "session.create" -> handleSessionCreate(connectionId, frame);
            case "session.join" -> handleSessionJoin(connectionId, frame);
            case "session.join_auto" -> handleSessionJoinAuto(connectionId, frame, sourceIp);
            case "ip.announce" -> handleIpAnnounce(connectionId, frame, sourceIp);
            case "ip.probe" -> handleIpProbe(connectionId, frame, sourceIp);
            case "session.close" -> handleSessionClose(connectionId, frame);
            case "sync.resume.challenge" -> handleSyncResumeChallenge(connectionId, frame);
            case "sync.resume" -> handleSyncResume(connectionId, frame);
            case "device.revoke" -> handleDeviceRevoke(connectionId, frame);
            case "clipboard.update" -> handleClipboardUpdate(connectionId, frame, body);
            case "clipboard.read" -> handleClipboardRead(connectionId, frame);
            case "signaling.offer", "signaling.answer", "signaling.ice" -> handleSignaling(connectionId, frame, body);
            default -> buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.UNKNOWN_ACTION, "Unrecognized action");
        };
    }

    private APIGatewayV2WebSocketResponse handleSessionCreate(String connectionId, WebSocketFrame frame) {
        String sessionId = (frame.sessionId() != null && !frame.sessionId().isBlank())
            ? frame.sessionId()
            : "sess-" + secureRandom.nextInt(1_000_000, 9_999_999);

        StorageMode mode = StorageMode.TEMPORARY;
        if (frame.storageMode() != null) {
            try {
                mode = StorageMode.valueOf(frame.storageMode().toUpperCase());
            } catch (IllegalArgumentException ignored) {}
        }

        int retentionDays = (frame.retentionDays() != null && frame.retentionDays() > 0)
            ? frame.retentionDays()
            : (mode == StorageMode.HISTORY ? 30 : 0);

        Session session = Session.create(sessionId, mode, retentionDays);
        sessionRepository.save(session);

        // Generate 6-digit numeric pairing code
        int codeInt = secureRandom.nextInt(100_000, 999_999);
        String pairingCode = String.valueOf(codeInt);

        // Store hashed pairing token
        pairingService.createPairingToken(sessionId, frame.deviceId(), pairingCode, Duration.ofMinutes(5));

        // Register initiator device
        if (frame.deviceId() != null && frame.publicSigningKeyB64() != null && frame.publicHpkeKeyB64() != null) {
            Device initiator = new Device(
                frame.deviceId(),
                sessionId,
                frame.publicSigningKeyB64(),
                frame.publicHpkeKeyB64(),
                DeviceRole.INITIATOR,
                DeviceStatus.ACTIVE,
                Instant.now()
            );
            deviceRepository.save(initiator);

            // Bind connection to sessionId and deviceId
            if (connectionId != null) {
                long ttl = Instant.now().getEpochSecond() + (2 * 3600);
                connectionRepository.save(new Connection(connectionId, sessionId, frame.deviceId(), Instant.now(), ttl));
            }
        }

        ObjectNode data = objectMapper.createObjectNode();
        data.put("sessionId", sessionId);
        data.put("pairingCode", pairingCode);
        data.put("storageMode", mode.name());
        data.put("retentionDays", retentionDays);
        data.put("keyEpoch", session.keyEpoch());

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleSessionJoin(String connectionId, WebSocketFrame frame) {
        if (frame.sessionId() == null || frame.pairingCode() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId and pairingCode required");
        }

        Optional<Session> optSession = sessionRepository.findById(frame.sessionId());
        if (optSession.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        Session session = optSession.get();
        if (session.status() == SessionStatus.LOCKED_OUT) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_LOCKED_OUT, "Session is permanently locked out due to multiple failed pairing attempts");
        }

        // Verify and consume pairing code (SEC-P1, SEC-P2, SEC-P3)
        boolean consumed = pairingService.verifyAndConsumeToken(frame.sessionId(), frame.pairingCode());
        if (!consumed) {
            return buildErrorResponse(401, frame.action(), frame.requestId(), ProtocolErrorCode.INVALID_PAIRING_CODE, "Invalid or expired pairing code");
        }

        return completeSessionJoin(connectionId, frame, session);
    }

    private APIGatewayV2WebSocketResponse handleSessionJoinAuto(String connectionId, WebSocketFrame frame, String sourceIp) {
        if (frame.sessionId() == null || frame.autoPairingToken() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId and autoPairingToken required");
        }

        Optional<Session> optSession = sessionRepository.findById(frame.sessionId());
        if (optSession.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        Session session = optSession.get();
        if (session.status() == SessionStatus.LOCKED_OUT) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_LOCKED_OUT, "Session is permanently locked out");
        }

        String ipHash = "IP#" + hashIp(sourceIp);
        Optional<IpDiscoveryRecord> optRecord = ipDiscoveryRepository.findByIpHash(ipHash);
        if (optRecord.isEmpty()) {
            return buildErrorResponse(401, frame.action(), frame.requestId(), ProtocolErrorCode.INVALID_PAIRING_CODE, "No active discovery session found on this network");
        }

        IpDiscoveryRecord record = optRecord.get();
        if (!record.sessionId().equals(frame.sessionId()) || !record.autoPairingToken().equals(frame.autoPairingToken())) {
            return buildErrorResponse(401, frame.action(), frame.requestId(), ProtocolErrorCode.INVALID_PAIRING_CODE, "Invalid auto-pairing token for this network");
        }

        return completeSessionJoin(connectionId, frame, session);
    }

    private APIGatewayV2WebSocketResponse completeSessionJoin(String connectionId, WebSocketFrame frame, Session session) {
        ObjectNode data = objectMapper.createObjectNode();
        data.put("sessionId", session.sessionId());
        data.put("status", "ACTIVE");
        data.put("keyEpoch", session.keyEpoch());

        // Register joiner device
        if (frame.deviceId() != null && frame.publicSigningKeyB64() != null && frame.publicHpkeKeyB64() != null) {
            Device joiner = new Device(
                frame.deviceId(),
                frame.sessionId(),
                frame.publicSigningKeyB64(),
                frame.publicHpkeKeyB64(),
                DeviceRole.JOINER,
                DeviceStatus.ACTIVE,
                Instant.now()
            );
            deviceRepository.save(joiner);

            if (connectionId != null) {
                long ttl = Instant.now().getEpochSecond() + (2 * 3600);
                connectionRepository.save(new Connection(connectionId, frame.sessionId(), frame.deviceId(), Instant.now(), ttl));
            }

            // 1. Notify existing peers in the session that a new device has joined
            List<Connection> peers = connectionRepository.findActiveBySessionId(frame.sessionId());
            ObjectNode notify = objectMapper.createObjectNode();
            notify.put("v", 1);
            notify.put("action", "peer.joined");
            notify.put("deviceId", frame.deviceId());
            notify.put("publicSigningKeyB64", frame.publicSigningKeyB64());
            notify.put("publicHpkeKeyB64", frame.publicHpkeKeyB64());

            String notifyJson = notify.toString();
            for (Connection p : peers) {
                if (!p.connectionId().equals(connectionId)) {
                    webSocketSender.postToConnection(p.connectionId(), notifyJson);
                }
            }

            // 2. Also send all existing active peers in the join response data
            List<Device> activeDevices = deviceRepository.findActiveDevices(frame.sessionId());
            ArrayNode peersArray = objectMapper.createArrayNode();
            for (Device d : activeDevices) {
                if (!d.deviceId().equals(frame.deviceId()) && d.status() == DeviceStatus.ACTIVE) {
                    ObjectNode dNode = objectMapper.createObjectNode();
                    dNode.put("deviceId", d.deviceId());
                    dNode.put("publicSigningKeyB64", d.publicSigningKeyB64());
                    dNode.put("publicHpkeKeyB64", d.publicHpkeKeyB64());
                    peersArray.add(dNode);
                }
            }
            data.set("peers", peersArray);
        }

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleIpAnnounce(String connectionId, WebSocketFrame frame, String sourceIp) {
        if (frame.sessionId() == null || frame.deviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId and deviceId required");
        }
        if (!isAuthorizedSessionConnection(connectionId, frame.sessionId(), frame.deviceId())) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Connection is not bound to the announcing device in this session");
        }

        Optional<Session> optSession = sessionRepository.findById(frame.sessionId());
        if (optSession.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        String ipHash = "IP#" + hashIp(sourceIp);
        String autoToken = "autotok-" + secureRandom.nextLong(100_000_000L, 999_999_999L);
        Instant now = Instant.now();
        Instant expiresAt = now.plus(Duration.ofMinutes(5));
        long ttl = expiresAt.getEpochSecond();

        String deviceName = (frame.deviceName() != null && !frame.deviceName().isBlank())
            ? frame.deviceName()
            : "Nearby Device";

        IpDiscoveryRecord record = new IpDiscoveryRecord(
            ipHash,
            frame.sessionId(),
            frame.deviceId(),
            deviceName,
            frame.publicSigningKeyB64(),
            frame.publicHpkeKeyB64(),
            autoToken,
            expiresAt,
            ttl
        );
        ipDiscoveryRepository.save(record);

        ObjectNode data = objectMapper.createObjectNode();
        data.put("ipHash", ipHash);
        data.put("sessionId", frame.sessionId());
        data.put("autoPairingToken", autoToken);
        data.put("expiresAt", expiresAt.toString());

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleIpProbe(String connectionId, WebSocketFrame frame, String sourceIp) {
        String ipHash = "IP#" + hashIp(sourceIp);
        Optional<IpDiscoveryRecord> optRecord = ipDiscoveryRepository.findByIpHash(ipHash);

        ObjectNode data = objectMapper.createObjectNode();
        if (optRecord.isPresent()) {
            IpDiscoveryRecord record = optRecord.get();
            // Only report if it is a different device ID on the same IP
            if (frame.deviceId() == null || !frame.deviceId().equals(record.hostDeviceId())) {
                data.put("found", true);
                data.put("sessionId", record.sessionId());
                data.put("hostDeviceId", record.hostDeviceId());
                data.put("hostDeviceName", record.hostDeviceName());
                data.put("autoPairingToken", record.autoPairingToken());
                if (record.publicSigningKeyB64() != null) {
                    data.put("publicSigningKeyB64", record.publicSigningKeyB64());
                }
                if (record.publicHpkeKeyB64() != null) {
                    data.put("publicHpkeKeyB64", record.publicHpkeKeyB64());
                }
            } else {
                data.put("found", false);
            }
        } else {
            data.put("found", false);
        }

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private String extractSourceIp(APIGatewayV2WebSocketEvent event) {
        if (event != null && event.getRequestContext() != null && event.getRequestContext().getIdentity() != null) {
            String sourceIp = event.getRequestContext().getIdentity().getSourceIp();
            if (sourceIp != null && !sourceIp.isBlank()) {
                return sourceIp;
            }
        }
        if (event != null && event.getHeaders() != null) {
            String xff = event.getHeaders().get("X-Forwarded-For");
            if (xff == null) {
                xff = event.getHeaders().get("x-forwarded-for");
            }
            if (xff != null && !xff.isBlank()) {
                return xff.split(",")[0].trim();
            }
        }
        return "127.0.0.1";
    }

    private String hashIp(String sourceIp) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sourceIp.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private APIGatewayV2WebSocketResponse handleClipboardUpdate(String connectionId, WebSocketFrame frame, String rawBody) {
        if (frame.sessionId() == null || frame.header() == null || frame.payload() == null || frame.deviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId, deviceId, header, and payload required");
        }

        Optional<Session> optSession = sessionRepository.findById(frame.sessionId());
        if (optSession.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        Session session = optSession.get();

        JsonNode header = frame.header();
        JsonNode payload = frame.payload();

        String messageId = header.get("messageId").asText();
        String senderDeviceId = header.path("senderDeviceId").asText("");
        if (!frame.deviceId().equals(senderDeviceId)) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Frame deviceId does not match snapshot sender");
        }
        long logicalClock = header.get("logicalClock").asLong();
        String baseRevisionId = header.has("baseRevisionId") ? header.get("baseRevisionId").asText() : "";
        int keyEpoch = header.has("keyEpoch") ? header.get("keyEpoch").asInt() : 1;
        String contentType = header.has("contentType") ? header.get("contentType").asText() : "text/plain";
        int plaintextBytes = header.has("plaintextBytes") ? header.get("plaintextBytes").asInt() : 0;

        // SEC-11: Device Revocation & Key Epoch verification
        Optional<Device> senderDeviceOpt = deviceRepository.findBySessionAndDeviceId(session.sessionId(), senderDeviceId);
        if (senderDeviceOpt.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_NOT_FOUND, "Sender device not found");
        }
        if (senderDeviceOpt.get().status() == DeviceStatus.REVOKED) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_REVOKED, "Device has been revoked from session");
        }
        if (!isAuthorizedSessionConnection(connectionId, frame.sessionId(), senderDeviceId)) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Connection is not bound to the snapshot sender");
        }
        if (keyEpoch != session.keyEpoch()) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Clipboard update key epoch does not match the current session epoch");
        }

        String ciphertext = payload.get("ciphertext").asText();
        String nonce = payload.get("nonce").asText();
        String signature = frame.snapshotSignature() != null ? frame.snapshotSignature() : "";
        String keyEnvelopesJson = frame.keyEnvelopes() != null ? frame.keyEnvelopes().toString() : "[]";

        Instant now = Instant.now();
        Instant expiresAt = null;
        if (session.storageMode() == StorageMode.TEMPORARY) {
            expiresAt = now.plusSeconds(600);
        } else if (session.storageMode() == StorageMode.HISTORY) {
            int days = session.retentionDays() > 0 ? session.retentionDays() : 30;
            expiresAt = now.plus(Duration.ofDays(days));
        }
        long ttl = (expiresAt != null) ? expiresAt.getEpochSecond() : 0L;

        ClipboardSnapshot snapshot = new ClipboardSnapshot(
            session.sessionId(),
            messageId,
            senderDeviceId,
            logicalClock,
            baseRevisionId,
            keyEpoch,
            contentType,
            plaintextBytes,
            ciphertext,
            nonce,
            signature,
            keyEnvelopesJson,
            now,
            expiresAt,
            ttl
        );

        // Save snapshot (if temporary/history; ephemeral mode ignores)
        clipboardRepository.save(session, snapshot);

        // Broadcast to all other peers in session
        List<Connection> peers = connectionRepository.findActiveBySessionId(session.sessionId());
        for (Connection peer : peers) {
            if (!peer.connectionId().equals(connectionId)) {
                webSocketSender.postToConnection(peer.connectionId(), rawBody);
            }
        }

        ObjectNode data = objectMapper.createObjectNode();
        data.put("status", "OK");
        data.put("messageId", messageId);
        data.put("logicalClock", logicalClock);

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleClipboardRead(String connectionId, WebSocketFrame frame) {
        if (frame.sessionId() == null || frame.deviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId and deviceId required");
        }

        Optional<Session> optSession = sessionRepository.findById(frame.sessionId());
        if (optSession.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        Session session = optSession.get();
        if (!isAuthorizedSessionConnection(connectionId, session.sessionId(), frame.deviceId())) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Connection is not bound to this session device");
        }
        Optional<Device> devOpt = deviceRepository.findBySessionAndDeviceId(session.sessionId(), frame.deviceId());
        if (devOpt.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_NOT_FOUND, "Device not found in session");
        }
        if (devOpt.get().status() == DeviceStatus.REVOKED) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_REVOKED, "Device has been revoked from session");
        }

        Optional<ClipboardSnapshot> snapshot = clipboardRepository.findLatest(session);
        ObjectNode data = objectMapper.createObjectNode();
        if (snapshot.isPresent()) {
            ClipboardSnapshot s = snapshot.get();
            data.put("messageId", s.messageId());
            data.put("logicalClock", s.logicalClock());
            data.put("payloadCiphertext", s.payloadCiphertext());
            data.put("payloadNonce", s.payloadNonce());
            data.put("snapshotSignature", s.snapshotSignature());
        }

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleSessionClose(String connectionId, WebSocketFrame frame) {
        if (frame.sessionId() == null || frame.deviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId and deviceId required");
        }
        if (!isAuthorizedSessionConnection(connectionId, frame.sessionId(), frame.deviceId())) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Connection is not authorized to close this session");
        }

        String sessionId = frame.sessionId();

        // 1. Delete all clipboard snapshots from ClipSyncClipboard
        clipboardRepository.deleteAllForSession(sessionId);

        // 2. Delete all devices for session
        deviceRepository.deleteAllForSession(sessionId);

        // 3. Delete pairing token
        pairingService.deletePairingToken(sessionId);

        // 4. Disconnect and remove active connections
        List<Connection> peers = connectionRepository.findActiveBySessionId(sessionId);
        for (Connection peer : peers) {
            connectionRepository.remove(peer.connectionId());
        }

        // 5. Delete session from ClipSyncRegistry
        sessionRepository.delete(sessionId);

        ObjectNode data = objectMapper.createObjectNode();
        data.put("status", "CLOSED");
        data.put("sessionId", sessionId);

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleSyncResumeChallenge(String connectionId, WebSocketFrame frame) {
        if (connectionId == null || frame.sessionId() == null || frame.deviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER,
                "sessionId and deviceId are required for a resume challenge");
        }

        Optional<Session> session = sessionRepository.findById(frame.sessionId());
        if (session.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        Optional<Device> device = deviceRepository.findBySessionAndDeviceId(frame.sessionId(), frame.deviceId());
        if (device.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_NOT_FOUND, "Device not found in session");
        }
        if (device.get().status() != DeviceStatus.ACTIVE) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_REVOKED, "Device is not active in this session");
        }

        // API Gateway supplies this connection ID; the client must prove it owns
        // the registered signing key before the server binds this socket to a device.
        ObjectNode data = objectMapper.createObjectNode();
        data.put("connectionId", connectionId);
        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleSyncResume(String connectionId, WebSocketFrame frame) {
        if (connectionId == null || frame.sessionId() == null || frame.deviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER,
                "sessionId and deviceId are required");
        }

        Optional<Session> optSession = sessionRepository.findById(frame.sessionId());
        if (optSession.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        Session session = optSession.get();
        Optional<Device> resumeDevice = deviceRepository.findBySessionAndDeviceId(session.sessionId(), frame.deviceId());
        if (resumeDevice.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_NOT_FOUND, "Device not found in session");
        }
        if (resumeDevice.get().status() != DeviceStatus.ACTIVE) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_REVOKED, "Device is not active in this session");
        }
        if (frame.resumeSignature() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER,
                "resumeSignature is required");
        }
        if (!verifyResumeSignature(resumeDevice.get(), connectionId, frame.sessionId(), frame.deviceId(), frame.resumeSignature())) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Invalid device signature for session resume");
        }

        // Re-bind the new API Gateway connection only after verifying possession
        // of the registered ECDSA key. A device ID alone is never authentication.
        long connectionTtl = Instant.now().getEpochSecond() + (2 * 3600);
        connectionRepository.save(new Connection(
            connectionId, session.sessionId(), frame.deviceId(), Instant.now(), connectionTtl
        ));

        ObjectNode data = objectMapper.createObjectNode();
        data.put("sessionId", session.sessionId());
        data.put("storageMode", session.storageMode().name());
        data.put("retentionDays", session.retentionDays());
        data.put("keyEpoch", session.keyEpoch());

        ArrayNode peersArray = objectMapper.createArrayNode();
        for (Device peer : deviceRepository.findActiveDevices(session.sessionId())) {
            if (!peer.deviceId().equals(frame.deviceId())) {
                ObjectNode peerNode = objectMapper.createObjectNode();
                peerNode.put("deviceId", peer.deviceId());
                peerNode.put("publicSigningKeyB64", peer.publicSigningKeyB64());
                peerNode.put("publicHpkeKeyB64", peer.publicHpkeKeyB64());
                peersArray.add(peerNode);
            }
        }
        data.set("peers", peersArray);

        if (session.storageMode() == StorageMode.EPHEMERAL) {
            data.putNull("latestSnapshot");
            data.putArray("revisions");
            return buildOkResponse(frame.action(), frame.requestId(), data);
        }

        Optional<ClipboardSnapshot> latest = clipboardRepository.findLatest(session);
        if (latest.isPresent()) {
            ClipboardSnapshot snapshot = latest.get();
            ObjectNode snapshotNode = objectMapper.createObjectNode();
            snapshotNode.put("messageId", snapshot.messageId());
            snapshotNode.put("logicalClock", snapshot.logicalClock());
            snapshotNode.put("payloadCiphertext", snapshot.payloadCiphertext());
            snapshotNode.put("payloadNonce", snapshot.payloadNonce());
            snapshotNode.put("snapshotSignature", snapshot.snapshotSignature());
            snapshotNode.put("keyEnvelopesJson", snapshot.keyEnvelopesJson());
            data.set("latestSnapshot", snapshotNode);
        } else {
            data.putNull("latestSnapshot");
        }

        if (session.storageMode() == StorageMode.HISTORY) {
            List<ClipboardSnapshot> revisions = clipboardRepository.listRevisions(session);
            ArrayNode revisionArray = objectMapper.createArrayNode();
            for (ClipboardSnapshot revision : revisions) {
                ObjectNode revisionNode = objectMapper.createObjectNode();
                revisionNode.put("messageId", revision.messageId());
                revisionNode.put("logicalClock", revision.logicalClock());
                revisionNode.put("createdAt", revision.createdAt().toString());
                revisionNode.put("payloadCiphertext", revision.payloadCiphertext());
                revisionNode.put("payloadNonce", revision.payloadNonce());
                revisionNode.put("snapshotSignature", revision.snapshotSignature());
                revisionNode.put("keyEnvelopesJson", revision.keyEnvelopesJson());
                revisionArray.add(revisionNode);
            }
            data.set("revisions", revisionArray);
        } else {
            data.putArray("revisions");
        }

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private boolean verifyResumeSignature(Device device, String connectionId, String sessionId,
                                          String deviceId, String signatureBase64Url) {
        try {
            byte[] publicKeyBytes = Base64.getUrlDecoder().decode(device.publicSigningKeyB64());
            PublicKey publicKey = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(publicKeyBytes));

            byte[] signatureBytes = Base64.getUrlDecoder().decode(signatureBase64Url);
            // Web Crypto returns the P-256 signature as fixed-width r||s (64 bytes).
            // DER is also accepted for Java clients and interoperability tests.
            byte[] derSignature = signatureBytes.length == 64
                ? rawEcdsaSignatureToDer(signatureBytes)
                : signatureBytes;

            String canonicalPayload = "{\"connectionId\":" + objectMapper.writeValueAsString(connectionId)
                + ",\"deviceId\":" + objectMapper.writeValueAsString(deviceId)
                + ",\"purpose\":\"clipsync-session-resume-v1\",\"sessionId\":"
                + objectMapper.writeValueAsString(sessionId) + "}";

            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(derSignature);
        } catch (Exception e) {
            return false;
        }
    }

    private byte[] rawEcdsaSignatureToDer(byte[] rawSignature) {
        if (rawSignature.length != 64) {
            throw new IllegalArgumentException("P-256 signature must be 64 bytes");
        }
        byte[] r = derInteger(Arrays.copyOfRange(rawSignature, 0, 32));
        byte[] s = derInteger(Arrays.copyOfRange(rawSignature, 32, 64));
        ByteArrayOutputStream sequence = new ByteArrayOutputStream();
        sequence.write(0x30);
        sequence.write(r.length + s.length);
        sequence.writeBytes(r);
        sequence.writeBytes(s);
        return sequence.toByteArray();
    }

    private byte[] derInteger(byte[] value) {
        int firstNonZero = 0;
        while (firstNonZero < value.length - 1 && value[firstNonZero] == 0) {
            firstNonZero++;
        }
        byte[] magnitude = Arrays.copyOfRange(value, firstNonZero, value.length);
        boolean needsLeadingZero = (magnitude[0] & 0x80) != 0;
        ByteArrayOutputStream integer = new ByteArrayOutputStream();
        integer.write(0x02);
        integer.write(magnitude.length + (needsLeadingZero ? 1 : 0));
        if (needsLeadingZero) {
            integer.write(0x00);
        }
        integer.writeBytes(magnitude);
        return integer.toByteArray();
    }

    private APIGatewayV2WebSocketResponse handleDeviceRevoke(String connectionId, WebSocketFrame frame) {
        if (frame.sessionId() == null || frame.deviceId() == null || frame.targetDeviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId, deviceId, and targetDeviceId required");
        }

        Optional<Session> optSession = sessionRepository.findById(frame.sessionId());
        if (optSession.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.SESSION_NOT_FOUND, "Session not found");
        }

        Session session = optSession.get();
        if (!isAuthorizedSessionConnection(connectionId, session.sessionId(), frame.deviceId())) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Connection is not bound to the requesting device");
        }

        Optional<Device> callerOpt = deviceRepository.findBySessionAndDeviceId(session.sessionId(), frame.deviceId());
        if (callerOpt.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_NOT_FOUND, "Caller device not found");
        }
        if (callerOpt.get().status() == DeviceStatus.REVOKED) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_REVOKED, "Caller device is revoked");
        }

        Optional<Device> targetOpt = deviceRepository.findBySessionAndDeviceId(session.sessionId(), frame.targetDeviceId());
        if (targetOpt.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_NOT_FOUND, "Target device not found");
        }

        // 1. Mark target device revoked
        deviceRepository.revokeDevice(session.sessionId(), frame.targetDeviceId());

        // 2. Advance session keyEpoch
        Session updatedSession = session.withIncrementedKeyEpoch();
        sessionRepository.save(updatedSession);

        // 3. Notify all connected peers and disconnect target device connections
        List<Connection> peers = connectionRepository.findActiveBySessionId(session.sessionId());
        ObjectNode notify = objectMapper.createObjectNode();
        notify.put("v", 1);
        notify.put("action", "device.revoked");
        notify.put("sessionId", session.sessionId());
        notify.put("revokedDeviceId", frame.targetDeviceId());
        notify.put("keyEpoch", updatedSession.keyEpoch());
        String notifyJson = notify.toString();

        for (Connection peer : peers) {
            webSocketSender.postToConnection(peer.connectionId(), notifyJson);
            if (peer.deviceId().equals(frame.targetDeviceId())) {
                connectionRepository.remove(peer.connectionId());
            }
        }

        ObjectNode data = objectMapper.createObjectNode();
        data.put("status", "REVOKED");
        data.put("revokedDeviceId", frame.targetDeviceId());
        data.put("keyEpoch", updatedSession.keyEpoch());

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private APIGatewayV2WebSocketResponse handleSignaling(String connectionId, WebSocketFrame frame, String rawBody) {
        if (frame.sessionId() == null || frame.targetDeviceId() == null || frame.deviceId() == null) {
            return buildErrorResponse(400, frame.action(), frame.requestId(), ProtocolErrorCode.MISSING_PARAMETER, "sessionId, deviceId, and targetDeviceId required");
        }
        if (!isAuthorizedSessionConnection(connectionId, frame.sessionId(), frame.deviceId())) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.UNAUTHORIZED, "Connection is not bound to the signaling sender");
        }

        Optional<Device> senderOpt = deviceRepository.findBySessionAndDeviceId(frame.sessionId(), frame.deviceId());
        if (senderOpt.isEmpty()) {
            return buildErrorResponse(404, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_NOT_FOUND, "Sender device not found");
        }
        if (senderOpt.get().status() == DeviceStatus.REVOKED) {
            return buildErrorResponse(403, frame.action(), frame.requestId(), ProtocolErrorCode.DEVICE_REVOKED, "Device has been revoked from session");
        }

        List<Connection> peers = connectionRepository.findActiveBySessionId(frame.sessionId());
        for (Connection peer : peers) {
            if (peer.deviceId().equals(frame.targetDeviceId())) {
                webSocketSender.postToConnection(peer.connectionId(), rawBody);
            }
        }

        ObjectNode data = objectMapper.createObjectNode();
        data.put("relayed", true);
        data.put("targetDeviceId", frame.targetDeviceId());

        return buildOkResponse(frame.action(), frame.requestId(), data);
    }

    private boolean isAuthorizedSessionConnection(String connectionId, String sessionId, String deviceId) {
        if (connectionId == null || sessionId == null || deviceId == null) {
            return false;
        }
        return connectionRepository.findByConnectionId(connectionId)
            .filter(connection -> sessionId.equals(connection.sessionId())
                && deviceId.equals(connection.deviceId()))
            .isPresent();
    }

    private APIGatewayV2WebSocketResponse buildOkResponse(String action, String requestId, JsonNode data) {
        WebSocketResponse responseDto = WebSocketResponse.ok(action, requestId, data);
        APIGatewayV2WebSocketResponse resp = new APIGatewayV2WebSocketResponse();
        resp.setStatusCode(200);
        try {
            resp.setBody(objectMapper.writeValueAsString(responseDto));
        } catch (Exception e) {
            resp.setBody("{\"status\":\"OK\"}");
        }
        return resp;
    }

    private APIGatewayV2WebSocketResponse buildErrorResponse(int statusCode, String action, String requestId, String errorCode, String errorMessage) {
        WebSocketResponse responseDto = WebSocketResponse.error(action, requestId, errorCode, errorMessage);
        APIGatewayV2WebSocketResponse resp = new APIGatewayV2WebSocketResponse();
        resp.setStatusCode(statusCode);
        try {
            resp.setBody(objectMapper.writeValueAsString(responseDto));
        } catch (Exception e) {
            resp.setBody("{\"status\":\"ERROR\",\"errorCode\":\"" + errorCode + "\"}");
        }
        return resp;
    }
}
