package com.remond.speechgateway.sip;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.dsp.NativeMedia;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SdpMediaOfferBuilder;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.service.SessionSetupException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.mjsip.sip.address.NameAddress;
import org.mjsip.sip.address.SipURI;
import org.mjsip.sip.dialog.DialogStatus;
import org.mjsip.sip.dialog.InviteDialog;
import org.mjsip.sip.dialog.InviteDialogListener;
import org.mjsip.sip.header.AllowHeader;
import org.mjsip.sip.header.MultipleHeader;
import org.mjsip.sip.message.SipMessage;
import org.mjsip.sip.provider.SipConfig;
import org.mjsip.sip.provider.SipId;
import org.mjsip.sip.provider.SipProvider;
import org.mjsip.sip.provider.SipProviderListener;
import org.mjsip.sip.transaction.InviteTransactionServer;
import org.mjsip.sip.transaction.TransactionServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.zoolu.net.IpAddress;
import org.mjsip.sdp.SdpMessage;

/** MjSIP owns parsing, dialog matching, transactions and retransmission timers. */
@Component
public final class SipUdpServer implements SmartLifecycle {

    private static final Logger LOGGER = LoggerFactory.getLogger(SipUdpServer.class);
    private static final String[] METHODS = {"INVITE", "ACK", "CANCEL", "BYE", "OPTIONS", "UPDATE"};
    private static final String SDP = "application/sdp";
    private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;
    private static final int SIGNALING_BACKLOG = 128;
    private static final int OVERLOAD_TRANSACTIONS = 16;

    @Autowired(required = false)
    private DirectDirectory directory;

    private String[] methods() {
        return directory == null ? METHODS : new String[]{"INVITE", "ACK", "CANCEL", "BYE", "OPTIONS", "UPDATE", "REGISTER"};
    }

    private final TelephoneSeat telephoneSeat;
    private final SessionManager sessions;
    private final GatewayProperties properties;
    private final SipRoutingProperties routing;
    private final JournalSource journals;
    @FunctionalInterface
    interface JournalSource {
        CallJournal begin(boolean check, String codec, long inviteNs);
    }
    private final int signalingBacklog;
    private final Set<String> closingCallIds = ConcurrentHashMap.newKeySet();
    private volatile SipRuntime runtime;
    private volatile boolean running;
    private volatile int port = -1;

    public SipUdpServer(SessionManager sessions, GatewayProperties properties) {
        this(sessions, properties, SipRoutingProperties.DISABLED);
    }

    @Autowired
    SipUdpServer(SessionManager sessions, GatewayProperties properties, SipRoutingProperties routing,
            TelephoneSeat seat) {
        this(sessions,properties,routing,SIGNALING_BACKLOG,CallJournal::begin,seat);
    }

    public SipUdpServer(SessionManager sessions, GatewayProperties properties, SipRoutingProperties routing) {
        this(sessions, properties, routing, SIGNALING_BACKLOG);
    }

    SipUdpServer(SessionManager sessions, GatewayProperties properties, SipRoutingProperties routing,
            int signalingBacklog) {
        this(sessions,properties,routing,signalingBacklog,CallJournal::begin);
    }

    SipUdpServer(SessionManager sessions, GatewayProperties properties, SipRoutingProperties routing,
            int signalingBacklog, JournalSource journals) {
        this(sessions,properties,routing,signalingBacklog,journals,new TelephoneSeat(false));
    }

    private SipUdpServer(SessionManager sessions, GatewayProperties properties, SipRoutingProperties routing,
            int signalingBacklog, JournalSource journals, TelephoneSeat telephoneSeat) {
        this.telephoneSeat = telephoneSeat;
        this.sessions = sessions;
        this.properties = properties;
        this.routing = routing;
        this.signalingBacklog = signalingBacklog;
        this.journals = journals;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (runtime != null && runtime.shards().stream().anyMatch(shard -> !shard.executor.isTerminated())) {
            throw new IllegalStateException("Previous SIP signaling shutdown is still in progress");
        }
        GatewayProperties.Sip sip = properties.sip();
        List<SignalingShard> shards = new ArrayList<>(sip.signalingShards());
        try {
            var udp = new SharedSipUdpTransport(sip.port(), new IpAddress(sip.bindAddress()));
            udp.tracing=sessions.tracing();
            try {
                for (int index = 0; index < sip.signalingShards(); index++) {
                    shards.add(new SignalingShard(index, udp, sip.advertiseAddress()));
                }
                runtime = new SipRuntime(udp, List.copyOf(shards));
                port = udp.getLocalPort();
                udp.start(runtime::receive);
                running = true;
            } catch (RuntimeException error) {
                running = false;
                port = -1;
                udp.close();
                shards.forEach(shard -> shard.executor.shutdownNow());
                runtime = null;
                throw error;
            }
            LOGGER.info("MjSIP listening on {}:{} with {} signaling shards", sip.bindAddress(), port, shards.size());
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("MjSIP failed to start", error);
        }
    }

    private void onUnmatchedRequest(SignalingShard shard, SipProvider stack, SipMessage request) {
        if (!request.isRequest() || request.isAck()) {
            return;
        }
        boolean accepting = running;
        boolean initialInvite = request.isInvite() && !request.getToHeader().hasTag();
        if (initialInvite && shard.receiving.overloaded) {
            shard.rejectOverloadedInvite(request);
            return;
        }
        if (!accepting && !initialInvite) {
            return;
        }
        if (accepting && initialInvite) {
            String callId = request.getCallIdHeader().getCallId();
            boolean available = !shard.calls.containsKey(callId) && !closingCallIds.contains(callId);
            new IncomingDialog(stack, request, new IncomingCall(callId, available, shard, shard.receiving.received));
            return;
        }
        String method = request.getRequestLine().getMethod();
        if (directory != null && accepting && "REGISTER".equals(method)) {
            new TransactionServer(stack, request, null).respondWith(directory.register(stack, request));
            return;
        }
        int status = !accepting ? 503 : switch (method) {
            case "OPTIONS" -> 200;
            case "INVITE", "BYE", "CANCEL", "UPDATE", "INFO" -> 481;
            default -> 405;
        };
        SipMessage response = stack.messageFactory().createResponse(request, status, null, null);
        if (status == 200 || status == 405) {
            response.setAllowHeader(new AllowHeader(methods()));
        }
        new TransactionServer(stack, request, null).respondWith(response);
    }

    static SessionCreateCommand mediaOffer(String callId, String sessionId, byte[] body,
            TranslationLanguages languages, String calledNumber, int sampleRate, boolean uplinkDenoise) throws SdpParseException {
        var initial = SdpOffer.media(body, NativeMedia.extended());
        var selected = initial.select(Boolean.getBoolean("mjsip.media.preferWide"));
        return mediaOffer(callId, sessionId, initial, selected,
                new SessionCreateCommand.SpeechRoute(calledNumber, sampleRate, languages, uplinkDenoise));
    }

    private static SessionCreateCommand mediaOffer(String callId, String sessionId, SdpOffer offer,
            CodecProfile chosen, SessionCreateCommand.SpeechRoute route) {
        var remote = new SdpMediaOfferBuilder.RemoteRtp(offer.connectionAddress(), offer.audioPort());
        String normalized = SdpMediaOfferBuilder.buildNegotiated(remote, chosen, offer.event(chosen),
                offer.eventRate(chosen), offer.ptimeMs());
        return SessionCreateCommand.sip(sessionId, callId, remote, chosen.codec(), normalized, route);
    }

    int boundPort() {
        return port;
    }

    @Override
    public synchronized void stop() {
        running = false;
        SipRuntime current = runtime;
        if (current == null || current.udp().isClosed()) {
            return;
        }
        current.udp().beginDrain();
        try {
            var stops = current.shards().stream().map(SignalingShard::stop).toArray(CompletableFuture<?>[]::new);
            CompletableFuture.allOf(stops).get(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            runtime = null;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException error) {
            LOGGER.warn("MjSIP shutdown did not finish cleanly", error);
        } finally {
            current.udp().close();
            port = -1;
        }
    }

    @Override
    public boolean isRunning() {
        SipRuntime current = runtime;
        return running && current != null && current.udp().isBound();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    private final class IncomingCall implements InviteDialogListener {
        private final String callId;
        private final boolean acceptedCallId;
        private final SignalingShard shard;
        private final long answerDeadline;
        private final long inviteReceived;
        private final ScheduledThreadPoolExecutor callSignaling;
        private IncomingDialog dialog;
        private ScheduledFuture<?> answerTask;
        private ScheduledFuture<?> answerTimeout;
        private SessionManager.Setup setup;
        private long answerStarted;
        private long modelWaitStarted;
        private ScheduledFuture<?> mediaWatch;
        private GatewaySession session;
        private SipRoutingProperties.Route route;
        private long lastRtpCount;
        private long lastRtpNanos;
        private CallJournal journal=CallJournal.disabled();
        private boolean answered;
        private SipMediaRefresh refresh;
        private final long holdLimit=TimeUnit.SECONDS.toNanos(Math.clamp(
                Integer.getInteger("mjsip.media.maxHoldSeconds",300),5,3600));

        private IncomingCall(String callId, boolean acceptedCallId, SignalingShard shard, long received) {
            this.callId = callId;
            this.acceptedCallId = acceptedCallId;
            this.shard = shard;
            this.inviteReceived = received;
            this.answerDeadline = received + TimeUnit.MILLISECONDS.toNanos(
                    sessions.sipTimeoutMs() + properties.sip().answerDelayMs());
            this.callSignaling = shard.executor;
        }

        @Override
        public void onDlgInvite(InviteDialog received, NameAddress callee, NameAddress caller,
                SdpMessage sdp, SipMessage request) {
            if (!acceptedCallId) {
                received.refuse(482, null);
                return;
            }
            this.dialog = (IncomingDialog) received;
            var address = request.getRequestLine().getAddress();
            String destination = address.isSipURI() ? address.toSipURI().getUserName() : null;
            if (directory != null && !directory.accepts(destination, request)) {
                received.refuse(403, null);
                return;
            }
            String calledNumber = null;
            if (!routing.routes().isEmpty()) {
                calledNumber = destination;
                route = calledNumber == null ? null : routing.routes().get(calledNumber);
                if (route == null) {
                    received.refuse(404, null);
                    return;
                }
            }
            if (!request.hasContentTypeHeader()
                    || !SDP.equalsIgnoreCase(request.getContentTypeHeader().getContentType())) {
                received.refuse(415, null);
                return;
            }
            SessionCreateCommand offer;
            try {
                byte[] body = request.getBody();
                if (body == null || body.length == 0) {
                    received.refuse(488, null);
                    return;
                }
                var probe = request.getHeader("X-Mjsip-Probe");
                String sessionId = probe == null ? "" : probe.getValue().trim();
                var languageHeader = request.getHeader("X-Mjsip-Translation");
                TranslationLanguages languages = languageHeader == null || languageHeader.getValue().isBlank()
                        ? null : TranslationLanguages.fromSipHeader(languageHeader.getValue());
                int sampleRate = route != null && route.sampleRate() != null
                        ? route.sampleRate() : properties.agent().sampleRate();
                var selected=sessions.mediaPolicy(calledNumber,"udp");
                var settings=selected==null?null:selected.effective();
                var initial = SdpOffer.media(body, (settings == null || settings.extended()) && NativeMedia.extended());
                var chosen = initial.select(settings == null
                        ? Boolean.getBoolean("mjsip.media.preferWide") : settings.preferWide());
                var speech = new SessionCreateCommand.SpeechRoute(calledNumber, sampleRate, languages,
                        route != null && route.uplinkDenoise());
                offer = mediaOffer(callId, sessionId.matches("probe-[a-f0-9]{32}") ? sessionId : null,
                        initial, chosen, speech).withPolicy(selected);
                if (directory != null && !offer.remoteRtpAddress().startsWith("127.0.0.1:")) {
                    received.refuse(488, null);
                    return;
                }
                refresh=new SipMediaRefresh(initial,chosen,request.getRemoteAddress(),request.getRemotePort(),
                        request.getCSeqHeader().getSequenceNumber(),directory!=null);
            } catch (SdpParseException | IllegalArgumentException error) {
                received.refuse(488, null);
                return;
            }
            if (route!=null && ("9989".equals(destination) || route.playbook())
                    && route.usesAtd()) {
                var channel=request.getHeader("X-Mjsip-Test-Channel");
                String supplied=channel==null ? "" : channel.getValue().trim();
                var admission=telephoneSeat.admit(this,offer.remoteRtpAddress(),supplied);
                if (admission.refusal()!=0) {
                    received.refuse(admission.refusal(),null);
                    return;
                }
                try {
                    if (admission.check()) sessions.tracing().incoming(callId).protect();
                    journal=journals.begin(admission.check(),offer.codec().name(),inviteReceived);
                    journal.event("sip_invite",0,-1,"",Map.of());
                } catch (RuntimeException unavailable) {
                    // 诊断不可用时仍须继续建呼并沿正常路径归还席位。
                    journal=CallJournal.disabled();
                    LOGGER.warn("单通诊断不可用，继续接听");
                }
            }
            shard.calls.put(callId, this);
            answerTask = callSignaling.schedule(() -> startSetup(offer, destination),
                    properties.sip().answerDelayMs(), TimeUnit.MILLISECONDS);
        }

        private void startSetup(SessionCreateCommand offer, String destination) {
            if (!running || !dialog.isAwaitingAnswer()) {
                release();
                return;
            }
            answerStarted = System.nanoTime();
            if (answerDeadline - answerStarted <= 0) {
                failAnswer("sip_answer_timeout");
                return;
            }
            try {
                journal.event("sip_setup",0,-1,"",Map.of());
                SessionManager.Setup submitted = journal.enabled() ? sessions.beginSipSession(offer,destination,journal)
                        : sessions.beginSipSession(offer, destination);
                setup = submitted;
                submitted.timing().measure("sip.invite_to_setup", 0, inviteReceived, answerStarted, true);
                answerTimeout = callSignaling.schedule(() -> failAnswer("sip_answer_timeout"),
                        answerDeadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                submitted.completion().whenComplete((prepared, failure) -> {
                    try {
                        callSignaling.execute(() -> onSetupComplete(submitted, prepared, failure));
                    } catch (RejectedExecutionException stopped) {
                        // A late completion still owns its reservation even after signaling stops.
                        submitted.cancel();
                    }
                });
            } catch (SessionSetupException error) {
                failAnswer(error.reason());
            } catch (RuntimeException error) {
                LOGGER.warn("Unable to submit media setup for call {}", callId, error);
                failAnswer("setup_failed");
            }
        }

        private void onSetupComplete(SessionManager.Setup submitted, GatewaySession prepared, Throwable failure) {
            if (!running || setup != submitted || !dialog.isAwaitingAnswer()) {
                submitted.cancel();
                return;
            }
            if (answerDeadline - System.nanoTime() <= 0) {
                failAnswer("sip_answer_timeout");
                return;
            }
            if (failure != null) {
                Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
                if (cause instanceof SessionSetupException rejected) {
                    failAnswer(rejected.reason());
                } else {
                    LOGGER.warn("Unable to open media for call {}", callId, cause);
                    failAnswer("setup_failed");
                }
                return;
            }
            session = prepared;
            modelWaitStarted = System.nanoTime();
            answerWhenReady();
        }

        private void answerWhenReady() {
            if (!running || !dialog.isAwaitingAnswer()) {
                release();
                return;
            }
            try {
                if (answerDeadline - System.nanoTime() <= 0) {
                    failAnswer("sip_answer_timeout");
                    return;
                }
                SpeechStatus speech = session.speechStatus();
                if (!session.isActive() || speech.state() == SpeechStatus.State.UNAVAILABLE) {
                    LOGGER.info("SIP call {} cannot start speech: {}", callId, speech.reason());
                    failAnswer("speech_unavailable");
                    return;
                }
                if (speech.state() == SpeechStatus.State.CONNECTING) {
                    answerTask = callSignaling.schedule(this::answerWhenReady, 50, TimeUnit.MILLISECONDS);
                    return;
                }
                String advertised = properties.sip().advertiseAddress();
                NameAddress contact = new NameAddress(new SipURI("speech-gateway", advertised, port));
                if (answerDeadline - System.nanoTime() <= 0) {
                    failAnswer("sip_answer_timeout");
                    return;
                }
                dialog.respond(200, null, contact, SDP, session.sdpAnswer().getBytes(StandardCharsets.US_ASCII));
                answered=true;
                journal.event("sip_answer",0,-1,"",Map.of());
                answerTimeout.cancel(false);
                session.timing().elapsed("sip.speech_ready", 0, modelWaitStarted, true);
                session.timing().elapsed("sip.answer", 0, answerStarted, true);
                sessions.observeSip("speech_ready_wait", modelWaitStarted);
                sessions.observeSip("sip_answer", answerStarted);
            } catch (RuntimeException error) {
                LOGGER.warn("Unable to answer SIP call {}", callId, error);
                failAnswer("answer_failed");
            }
        }

        private void failAnswer(String reason) {
            boolean canRefuse = dialog.isAwaitingAnswer();
            if (canRefuse && setup != null) {
                setup.timing().elapsed("sip.answer", 0, answerStarted, false);
            }
            // 只存固定原因，不把底层异常、SIP 地址或原始 Call-ID 放进诊断。
            String failure=switch (reason==null ? "" : reason) {
                case "sip_answer_timeout","speech_unavailable","answer_failed","media_udp_unavailable",
                     "setup_cancelled","setup_queue_full","local_timeout","media_capacity","atd_capacity" -> reason;
                default -> "setup_failed";
            };
            release(failure);
            if (canRefuse) {
                sessions.sipUnavailable(reason);
                dialog.refuse(503, null);
            }
        }

        private void release() { release("closed"); }

        private void release(String reason) {
            boolean held=shard.calls.remove(callId, this);
            if (answerTask != null) {
                answerTask.cancel(false);
                answerTask = null;
            }
            if (answerTimeout != null) {
                answerTimeout.cancel(false);
                answerTimeout = null;
            }
            if (mediaWatch != null) {
                mediaWatch.cancel(false);
                mediaWatch = null;
            }
            SessionManager.Setup established = setup;
            if (held && journal.enabled()) {
                if (!answered || "rtp_timeout".equals(reason) || "speech_unavailable".equals(reason))
                    journal.event("failed",0,-1,"",Map.of("stage","sip","reason",reason));
                journal.event("sip_end",0,-1,"",Map.of("reason",reason,"answered",answered));
                // 只有未交接的建立失败在此收尾。异步建立可能仍在运行，等清理完成再兜底。
                if (session==null) {
                    if (established==null) journal.finish("failed");
                    else established.released().whenComplete((unused,error)->journal.finish("failed"));
                }
            }
            session = null;
            setup = null;
            if (established != null) {
                closingCallIds.add(callId);
                established.released().thenRun(() -> closingCallIds.remove(callId));
                telephoneSeat.releaseAfter(this, established.released());
                established.cancel();
            } else if (held) {
                telephoneSeat.release(this);
            }
        }

        @Override public void onDlgReInvite(InviteDialog dialog, SdpMessage sdp, SipMessage request) {
            negotiate(dialog,request,false);
        }

        private void negotiate(InviteDialog dialog,SipMessage request,boolean update) {
            try {
                if(!answered || session==null || mediaWatch==null || !session.isActive() ||
                        !refresh.acceptRequest(request.getRemoteAddress(),request.getRemotePort(),
                                request.getCSeqHeader().getSequenceNumber()))
                    throw new SdpParseException("对话不允许刷新");
                byte[] body=request.getBody();
                if(update && (body==null || body.length==0)) {
                    dialog.acceptUpdate(request,null);
                    return;
                }
                if(body==null || body.length==0 || !request.hasContentTypeHeader()
                        || !SDP.equalsIgnoreCase(request.getContentTypeHeader().getContentType()))
                    throw new SdpParseException("需要 SDP");
                var next=refresh.select(body);
                if(!session.refreshMedia(next)) throw new SdpParseException("媒体腿不可用");
                long now=System.nanoTime();
                refresh.applied(next,now);
                lastRtpNanos=now;
                lastRtpCount=session.receivedRtpPackets();
                String answer=refresh.answer(session.sdpAnswer());
                if(update) dialog.acceptUpdate(request,new SdpMessage(answer));
                else dialog.respond(200,null,new NameAddress(new SipURI("speech-gateway",
                        properties.sip().advertiseAddress(),port)),SDP,answer.getBytes(StandardCharsets.US_ASCII));
                journal.event("sip_refresh",0,-1,"",Map.of("direction",next.direction().attribute,
                        "packetMs",next.packetMs(),"update",update));
            } catch(SdpParseException | IllegalArgumentException bad) {
                if(session!=null) session.rejectedRefresh();
                // MjSIP 的 refuseUpdate() 固定发送 504。协商不兼容时应复用本次事务明确拒绝。
                if (update) dialog.respond(dialog.getSipProvider().messageFactory().createResponse(request, 488, null, null));
                else dialog.refuse(488,null);
            } catch(RuntimeException failed) {
                // 双端状态无法再保证一致时释放整条会话，不留下半连接。
                LOGGER.warn("SIP 媒体换端失败，正在释放会话",failed);
                try {dialog.terminate();} finally {release("refresh_failed");}
            }
        }
        @Override public void onDlgCancel(InviteDialog dialog, SipMessage request) {
            if(!answered) release("cancel");
        }
        @Override public void onDlgBye(InviteDialog dialog, SipMessage request) { release("bye"); }
        @Override public void onDlgClosed(InviteDialog dialog) { release(); }
        @Override public void onDlgInviteTimeout(InviteDialog dialog) { release("invite_timeout"); }
        @Override public void onDlgUpdate(InviteDialog dialog, SdpMessage sdp, SipMessage msg) { negotiate(dialog,msg,true); }
        @Override public void onDlgInfo(InviteDialog dialog, String pkg, String contentType, byte[] body, SipMessage msg) {}
        @Override public void onDlgInviteProvisionalResponse(InviteDialog d, int c, String r, String b, SipMessage m) {}
        @Override public void onDlgInviteReliableProvisionalResponse(InviteDialog d, int c, String r, String t, byte[] b, SipMessage m) {}
        @Override public void onDlgInviteReliableProvisionalResponseConfirmed(InviteDialog d, int c, SipMessage a, String t, byte[] b, SipMessage m) {}
        @Override public void onDlgInviteReliableProvisionalResponseTimeout(InviteDialog d, int c, SipMessage m) {}
        @Override public void onDlgInviteSuccessResponse(InviteDialog d, int c, String r, SdpMessage s, SipMessage m) {}
        @Override public void onDlgInviteRedirectResponse(InviteDialog d, int c, String r, MultipleHeader h, SipMessage m) {}
        @Override public void onDlgInviteFailureResponse(InviteDialog d, int c, String r, SipMessage m) {}
        @Override public void onDlgReInviteProvisionalResponse(InviteDialog d, int c, String r, SdpMessage s, SipMessage m) {}
        @Override public void onDlgReInviteSuccessResponse(InviteDialog d, int c, String r, SdpMessage s, SipMessage m) {}
        @Override public void onDlgReInviteFailureResponse(InviteDialog d, int c, String r, SipMessage m) {}
        @Override public void onDlgReInviteTimeout(InviteDialog d) {}
        @Override
        public void onDlgAck(InviteDialog dialog, SdpMessage sdp, SipMessage request) {
            if (session == null || mediaWatch != null) {
                return;
            }
            boolean keepalive = route != null && route.idleKeepalive() != null
                    ? route.idleKeepalive() : properties.media().idleKeepalive();
            session.onSipAnswered(keepalive);
            journal.event("sip_ack",0,-1,"",Map.of());
            lastRtpCount = session.receivedRtpPackets();
            lastRtpNanos = System.nanoTime();
            int timeoutSeconds = route != null && route.rtpTimeoutSeconds() != null
                    ? route.rtpTimeoutSeconds() : properties.media().rtpTimeoutSeconds();
            long timeout = TimeUnit.SECONDS.toNanos(timeoutSeconds);
            long interval = Math.min(TimeUnit.MILLISECONDS.toNanos(500), timeout / 4);
            mediaWatch = callSignaling.scheduleWithFixedDelay(() -> checkMedia(timeout), interval, interval,
                    TimeUnit.NANOSECONDS);
        }

        private void checkMedia(long timeout) {
            long now = System.nanoTime();
            long count = session.receivedRtpPackets();
            if (count != lastRtpCount) {
                lastRtpCount = count;
                lastRtpNanos = now;
            }
            boolean speechUnavailable = session.speechStatus().state() == SpeechStatus.State.UNAVAILABLE;
            boolean finished = session.hangupRequested();
            boolean idle=refresh.timedOut(now,lastRtpNanos,timeout,holdLimit);
            if ((!session.isActive() || finished || speechUnavailable || idle) && dialog.canSendBye()) {
                try {
                    dialog.bye();
                } catch (RuntimeException error) {
                    LOGGER.warn("Failed to send SIP BYE for {}", callId, error);
                    dialog.terminate();
                } finally {
                    release(finished ? "playbook_end" : speechUnavailable ? "speech_unavailable" :
                            idle ? "rtp_timeout" : "session_inactive");
                }
            }
        }
        @Override public void onDlgCall(InviteDialog d) {}
        @Override public void onDlgUpdateResponse(InviteDialog d, int c, String r, String b, SipMessage m) {}
        @Override public void onDlgByeSuccessResponse(InviteDialog d, int c, String r, SipMessage m) { release(); }
        @Override public void onDlgByeFailureResponse(InviteDialog d, int c, String r, SipMessage m) { release(); }
    }

    private static final class IncomingDialog extends InviteDialog {

        private IncomingDialog(SipProvider stack, SipMessage request, InviteDialogListener listener) {
            super(stack, request, listener);
        }

        private boolean isAwaitingAnswer() {
            return statusIs(DialogStatus.D_INVITED);
        }

        private boolean canSendBye() {
            return statusIs(DialogStatus.D_CALL);
        }
    }

    private record SipRuntime(SharedSipUdpTransport udp, List<SignalingShard> shards) {
        void receive(SipMessage message) {
            long received = System.nanoTime();
            var header = message.getCallIdHeader();
            if (header != null && (message.isRequest() || message.isResponse())) {
                int index = Math.floorMod(header.getCallId().hashCode(), shards.size());
                try {
                    shards.get(index).receive(udp, message, received);
                } catch (RuntimeException malformed) {
                    LOGGER.debug("MjSIP discarded a datagram before enqueue", malformed);
                }
            }
        }
    }

    // Only MjSIP's exact transaction and dialog IDs qualify for reserved ingress capacity.
    private static final class ShardProvider extends SipProvider {
        private final Set<SipId> registered = ConcurrentHashMap.newKeySet();

        ShardProvider(SipConfig config, ScheduledThreadPoolExecutor executor) {
            super(config, () -> executor);
        }

        @Override
        public synchronized void addSelectiveListener(SipId id, SipProviderListener listener) {
            super.addSelectiveListener(id, listener);
            registered.add(id);
        }

        @Override
        public synchronized void removeSelectiveListener(SipId id) {
            super.removeSelectiveListener(id);
            registered.remove(id);
        }

        @Override
        public synchronized void halt() {
            try {
                super.halt();
            } finally {
                registered.clear();
            }
        }
    }

    private final class SignalingShard {
        private final Map<String, IncomingCall> calls = new HashMap<>();
        private final Set<SipId> queuedInvites = ConcurrentHashMap.newKeySet();
        private final Set<OverloadInvite> rejections = new HashSet<>();
        private final Semaphore ordinary = new Semaphore(signalingBacklog);
        private final Semaphore inDialog = new Semaphore(signalingBacklog);
        private final Semaphore overload = new Semaphore(OVERLOAD_TRANSACTIONS);
        private final ScheduledThreadPoolExecutor executor;
        private final ShardProvider provider;
        private Datagram receiving;

        private SignalingShard(int index, SharedSipUdpTransport udp, String advertiseAddress) {
            executor = new ScheduledThreadPoolExecutor(1, task -> {
                Thread thread = new Thread(task, "mjsip-signaling-" + index);
                thread.setDaemon(true);
                return thread;
            });
            executor.setRemoveOnCancelPolicy(true);
            executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);

            var config = new SipConfig();
            config.setTransportProtocols(new String[0]);
            config.setAllowedMethods(methods());
            config.setViaAddrIPv4(advertiseAddress);
            config.setHostPort(udp.getLocalPort());
            provider = new ShardProvider(config, executor);
            // The outbound request factory advertises the single shared UDP socket.
            config.setTransportProtocols(new String[] {"udp"});
            provider.setTransport(udp);
            provider.addSelectiveListener(SipId.ANY_METHOD,
                    (stack, request) -> onUnmatchedRequest(this, stack, request));
        }

        private void receive(SharedSipUdpTransport udp, SipMessage message, long received) {
            boolean request = message.isRequest();
            SipId transaction = SipId.createTransactionId(!request, message);
            boolean initial = request && message.isInvite() && !message.getToHeader().hasTag();
            if (initial && queuedInvites.contains(transaction)) {
                return;
            }
            boolean matched = provider.registered.contains(transaction)
                    || provider.registered.contains(SipId.createDialogId(message));
            boolean related = matched || (request && message.isAck() && queuedInvites.contains(transaction))
                    || (request && message.isCancel() && matchesInvite(message));
            Semaphore permit;
            if (related && inDialog.tryAcquire()) {
                permit = inDialog;
            } else if (ordinary.tryAcquire()) {
                permit = ordinary;
            } else if (initial && !matched && overload.tryAcquire()) {
                permit = overload;
            } else {
                sessions.sipUnavailable("signaling_queue_full");
                return;
            }
            SipId initialId = initial && !matched ? transaction : null;
            if (initialId != null) {
                queuedInvites.add(initialId);
            }
            Datagram datagram = new Datagram(udp, message, received, permit, initialId);
            try {
                executor.execute(datagram);
            } catch (RejectedExecutionException ignored) {
                datagram.release();
            }
        }

        private boolean matchesInvite(SipMessage cancel) {
            var via = cancel.getViaHeader();
            if (via == null) {
                return false;
            }
            SipId invite = SipId.createTransactionServerId(cancel.getCallIdHeader().getCallId(),
                    cancel.getCSeqHeader().getSequenceNumber(), "INVITE", via.getSentBy(),
                    via.hasBranch() ? via.getBranch() : null);
            return provider.registered.contains(invite) || queuedInvites.contains(invite);
        }

        private void rejectOverloadedInvite(SipMessage request) {
            var transaction = new OverloadInvite(request);
            rejections.add(transaction);
            receiving.handedOff = true;
            try {
                sessions.sipUnavailable("signaling_overload");
                transaction.respondWith(503);
            } catch (RuntimeException | Error failed) {
                transaction.terminate();
                throw failed;
            }
        }

        private final class OverloadInvite extends InviteTransactionServer {
            OverloadInvite(SipMessage request) {
                super(provider, request, null);
            }

            @Override
            protected void doTerminate() {
                try {
                    super.doTerminate();
                } finally {
                    if (rejections.remove(this)) {
                        overload.release();
                    }
                }
            }
        }

        private final class Datagram implements Runnable {
            private final SharedSipUdpTransport udp;
            private final SipMessage message;
            private final long received;
            private final Semaphore permit;
            private final SipId initialId;
            private final boolean overloaded;
            private boolean handedOff;

            Datagram(SharedSipUdpTransport udp, SipMessage message, long received, Semaphore permit, SipId initialId) {
                this.udp = udp;
                this.message = message;
                this.received = received;
                this.permit = permit;
                this.initialId = initialId;
                this.overloaded = permit == overload;
            }

            @Override
            public void run() {
                receiving = this;
                try {
                    if (!udp.isClosed()) {
                        sessions.observeSip("signaling_queue", received);
                        provider.onReceivedMessage(udp, message);
                    }
                } catch (RuntimeException error) {
                    LOGGER.debug("MjSIP discarded a SIP message", error);
                } finally {
                    receiving = null;
                    release();
                }
            }

            private void release() {
                if (initialId != null) {
                    queuedInvites.remove(initialId);
                }
                if (!handedOff) {
                    permit.release();
                }
            }
        }

        private CompletableFuture<Void> stop() {
            return CompletableFuture.runAsync(() -> {
                try {
                    var active = new ArrayList<>(calls.values());
                    active.forEach(IncomingCall::release);
                    active.forEach(call -> call.dialog.terminate());
                    List.copyOf(rejections).forEach(OverloadInvite::terminate);
                } finally {
                    try {
                        provider.halt();
                    } finally {
                        executor.shutdown();
                    }
                }
            }, executor);
        }
    }
}
