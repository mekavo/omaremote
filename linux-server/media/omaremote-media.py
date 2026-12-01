#!/usr/bin/env python3
"""Private supervised WebRTC worker. No listener, PAM, or direct OS input.

The owning Rust host supplies bounded configuration/signaling through stdin.
Only the existing pinned local host API can authorize input. Never print
configuration, credentials, SDP, ICE or exception text to diagnostic output.
"""
import hashlib
import http.client
import json
import os
import queue
import signal
import ssl
import subprocess
import sys
import threading
import time
import stat
import secrets
from collections import deque
from urllib.parse import urlsplit

import gi
gi.require_version('Gst', '1.0')
gi.require_version('GstWebRTC', '1.0')
gi.require_version('GstSdp', '1.0')
from gi.repository import Gst, GstWebRTC, GstSdp, GLib  # noqa: E402

LIMIT = 131072
# Leave room for SRTP, UDP, and IPv6 headers on a 1280-byte tunnel interface.
RTP_MTU = 1150
# One textured desktop keyframe can exceed webrtcbin's 500-packet default.
# Keep a bounded repair history; this is not a playback/delivery queue.
RTX_HISTORY_PACKETS = 4096
RTX_HISTORY_MS = 2000


def configure_retransmission_history(_pipeline, _sub_bin, element):
    factory = element.get_factory()
    if factory is not None and factory.get_name() == 'rtprtxsend':
        element.set_property('max-size-packets', RTX_HISTORY_PACKETS)
        element.set_property('max-size-time', RTX_HISTORY_MS)

FAILURE_REASONS = frozenset(('unknown', 'worker_setup', 'recorder_exit', 'recorder_eos',
    'pipeline_error', 'pipeline_start_failed', 'transport_failed', 'offer_failed',
    'signaling_invalid', 'answer_failed', 'control_invalid'))

VIDEO_QUALITY_PROFILES = {
    # The default is the accepted encoder configuration; keep this exact
    # mapping stable for clients that omit the optional profile field.
    'balanced': dict(rate=60, crf=18, maxrate=8000, bufsize=32000, ipratio='1.8'),
    'text_clarity': dict(rate=60, crf=16, maxrate=10000, bufsize=40000, ipratio='1.8'),
    'save_data': dict(rate=45, crf=22, maxrate=4500, bufsize=18000, ipratio='1.8'),
}


def video_quality_profile(config):
    profile = config.get('video_quality_profile', 'balanced')
    require(isinstance(profile, str) and profile in VIDEO_QUALITY_PROFILES)
    return profile, VIDEO_QUALITY_PROFILES[profile]


def require(condition):
    if not condition:
        raise ValueError("invalid media protocol or identity")


class MediaTelemetry:
    """Bounded numeric metadata only; never encoded bytes, config or input.

    A private explicitly supplied TMPDIR is required. File IO runs outside
    GStreamer's streaming/signaling threads. This trace survives disconnect
    for diagnosis, with PID and monotonic age to distinguish old sessions.
    """
    def __init__(self, directory=None):
        self.started = time.monotonic()
        self.frames = deque(maxlen=900)
        self.count = 0
        self.last = None
        self.lock = threading.Lock()
        self.stopped = threading.Event()
        self.thread = None
        self.directory = None
        self.failure_record = None
        if directory and os.path.isabs(directory):
            fd = None
            try:
                fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
                info = os.fstat(fd)
                if info.st_uid == os.getuid() and stat.S_IMODE(info.st_mode) == 0o700:
                    self.directory = fd
                    fd = None
            except OSError:
                pass
            finally:
                if fd is not None:
                    os.close(fd)

    def record(self, size, keyframe, now=None):
        require(type(size) is int and 0 <= size <= 16 * 1024 * 1024 and type(keyframe) is bool)
        now = time.monotonic() if now is None else now
        with self.lock:
            self.count += 1
            self.frames.append([self.count, round((now-self.started)*1000, 2), size,
                                keyframe, round((now-self.last)*1000, 2) if self.last is not None else 0])
            self.last = now

    def snapshot(self):
        with self.lock:
            return {'version': 1, 'pid': os.getpid(), 'frames_total': self.count,
                    'age_ms': round((time.monotonic()-self.started)*1000, 2),
                    'columns': ['frame', 'elapsed_ms', 'encoded_bytes', 'keyframe', 'arrival_gap_ms'],
                    'frames': list(self.frames)}

    def record_failure(self, reason, recorder_exit=None, gst_code=None):
        require(reason in FAILURE_REASONS)
        require(recorder_exit is None or type(recorder_exit) is int and -255 <= recorder_exit <= 255)
        require(gst_code is None or type(gst_code) is int and -(2**31) <= gst_code < 2**31)
        with self.lock:
            if self.failure_record is None:
                self.failure_record = dict(version=1, pid=os.getpid(), reason=reason,
                    recorder_exit=recorder_exit, gst_code=gst_code, frames_total=self.count,
                    age_ms=round((time.monotonic()-self.started)*1000, 2))

    def _publish_file(self, target, value):
        if self.directory is None:
            return
        name = '.media-trace-' + secrets.token_hex(12)
        try:
            fd = os.open(name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                         0o600, dir_fd=self.directory)
            with os.fdopen(fd, 'w') as output:
                json.dump(value, output, separators=(',', ':'))
            os.replace(name, target, src_dir_fd=self.directory, dst_dir_fd=self.directory)
        finally:
            try:
                os.unlink(name, dir_fd=self.directory)
            except FileNotFoundError:
                pass

    def publish(self):
        self._publish_file('media-telemetry.json', self.snapshot())
        with self.lock:
            failure = self.failure_record
        if failure is not None:
            self._publish_file('media-failure.json', failure)

    def start(self):
        if self.directory is None:
            return
        def writer():
            try:
                while not self.stopped.wait(1):
                    try:
                        self.publish()
                    except (OSError, ValueError):
                        pass  # Diagnostic failures must not interrupt the desktop.
                try:
                    self.publish()
                except (OSError, ValueError):
                    pass
            finally:
                os.close(self.directory)
                self.directory = None
        self.thread = threading.Thread(target=writer, name='omaremote-media-metadata', daemon=True)
        self.thread.start()

    def close(self):
        self.stopped.set()
        if self.thread is not None:
            self.thread.join(timeout=1)
        elif self.directory is not None:
            os.close(self.directory)
            self.directory = None


class InputQueue:
    """Bounded FIFO; only adjacent intermediate motion can be superseded.

    Preserve press/release positions and barriers such as typing or scrolling.
    A superseded motion gets202, not an assertion that its position executed.
    """
    def __init__(self):
        self.condition = threading.Condition()
        self.pending = deque()
        self.previous = None

    def submit(self, request_id, body):
        with self.condition:
            mergeable = (body.get('type') == 'move' or
                body.get('type') == 'pointer' and self.previous is not None and
                self.previous.get('type') == 'pointer' and body.get('buttons') == self.previous.get('buttons'))
            superseded = None
            if self.pending and mergeable and self.pending[-1][2]:
                old_id, old, _ = self.pending[-1]
                if body.get('type') == old.get('type') == 'pointer' and body.get('buttons') == old.get('buttons'):
                    superseded = old_id
                elif body.get('type') == old.get('type') == 'move':
                    if all(type(v) is int for v in (body.get('dx'),body.get('dy'),old.get('dx'),old.get('dy'))):
                        dx,dy = body['dx']+old['dx'],body['dy']+old['dy']
                        if -32768 <= dx <= 32768 and -32768 <= dy <= 32768:
                            body = dict(body,dx=dx,dy=dy);superseded = old_id
                if superseded is not None:
                    self.pending.pop()
            if len(self.pending) >= 64:
                raise queue.Full
            self.pending.append((request_id,body,mergeable))
            self.previous = dict(body)
            self.condition.notify()
            return superseded

    def get(self):
        with self.condition:
            while not self.pending:
                self.condition.wait()
            request_id,body,_ = self.pending.popleft()
            return request_id,body


def read_message():
    data = sys.stdin.buffer.readline(LIMIT + 1)
    if not data:
        return None
    if len(data) > LIMIT or not data.endswith(b'\n'):
        raise ValueError('invalid framing')
    value = json.loads(data)
    if not isinstance(value, dict):
        raise ValueError('invalid object')
    return value


class LocalInput:
    def __init__(self, config):
        address = urlsplit('https://' + config['endpoint'])
        require(address.hostname and address.port and address.username is None and address.password is None and not address.path and not address.query and not address.fragment)
        self.host, self.port = address.hostname, address.port
        self.pin = config['fingerprint']
        require(len(self.pin) == 64 and all(c in '0123456789abcdef' for c in self.pin))
        self.token, self.lease = config['token'], config['lease']
        require(0 < len(self.token) <= 1024 and all(33 <= ord(c) <= 126 for c in self.token))
        require(len(self.lease) == 48 and all(c in '0123456789abcdef' for c in self.lease))
        self.connection = None
        self.last_used = 0
        self.lock = threading.Lock()
        self.closed = False

    def _disconnect(self):
        if self.connection:
            self.connection.close()
        self.connection = None

    def close(self):
        with self.lock:
            self.closed = True
            self._disconnect()

    def apply(self, body):
        with self.lock:
            if self.closed:
                return 503
            return self._apply(body)

    def _apply(self, body):
        # Never replay an input command after an ambiguous response loss.
        try:
            if time.monotonic() - self.last_used >= 4:
                self._disconnect()
            if self.connection is None:
                connection = http.client.HTTPSConnection(self.host, self.port,
                    context=ssl._create_unverified_context(), timeout=2)
                # Only explicit connect followed by pin verification may open a socket.
                connection.auto_open = False
                self.connection = connection
                connection.connect()
                # Authenticate the exact host image before sending any grant.
                require(hashlib.sha256(connection.sock.getpeercert(binary_form=True)).hexdigest() == self.pin)
            self.connection.request('POST', '/input', json.dumps(body).encode(), {
                'Authorization': 'Bearer ' + self.token,
                'X-Omaremote-Session': self.lease,
                'Connection': 'keep-alive', 'Content-Type': 'application/json'})
            response = self.connection.getresponse()
            require(response.length is not None and response.length <= 4096)
            response.read(4097)
            status = response.status
            self.last_used = time.monotonic()
            if response.will_close:
                self._disconnect()
            return status
        except Exception:
            self._disconnect()
            return 503


def capture_source(config):
    """Only host-selected geometry/program; no remote pipeline or shell string."""
    width, height = config['width'], config['height']
    _profile_name, profile = video_quality_profile(config)
    require(type(width) is int and type(height) is int and 2 <= width <= 4096 and 2 <= height <= 4096)
    output, recorder = config['output'], config['recorder']
    require(isinstance(output, str) and output and not output.startswith('-') and len(output) <= 128)
    require(isinstance(recorder, str) and os.path.isabs(recorder))
    # The host's unprivileged exec wrapper installs PDEATHSIG and checks the
    # expected worker PID, covering death before the wrapper starts too.
    executable = config['host_executable']
    require(isinstance(executable, str) and os.path.isabs(executable))
    child = subprocess.Popen([executable, '--run-media-recorder', str(os.getpid()), recorder,
        '-o', output, '-D', '-r', str(profile['rate']), '-y', '-c', 'libx264', '-m', 'h264',
        '-x', 'yuv420p', '-p', 'profile=baseline', '-p', 'preset=veryfast',
        '-p', 'tune=zerolatency',
        '-p', 'g=90', '-p', 'bf=0', '-p', f"crf={profile['crf']}",
        # The smaller reservoir repeatedly destroys refresh-frame quality on
        # textured desktops. Keep capped CRF and the established timing/GOP;
        # this accounting reservoir is not a playback queue. Physical-link
        # burst/latency acceptance remains mandatory before deployment.
        '-p', f"x264-params=vbv-maxrate={profile['maxrate']}:vbv-bufsize={profile['bufsize']}:ipratio={profile['ipratio']}",
        '-F', f'scale={width}:{height}', '-f', '/dev/stdout'],
        stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    return child, f'fdsrc fd={child.stdout.fileno()} is-live=true do-timestamp=true ! h264parse name=video_parser ! video/x-h264,alignment=au ! '


class Worker:
    def __init__(self, config, loop):
        self.loop = loop
        self.failure_lock = threading.Lock()
        self.failed = False
        self.closed = False
        self.stdout_lock = threading.Lock()
        self.local_input = LocalInput(config)
        self.control_queue = InputQueue()
        self.last_id = 0
        self.candidate_lock = threading.Lock()
        self.remote = False
        self.candidates = []
        self.answered = False
        self.video_quality_profile, profile = video_quality_profile(config)
        self.video_rate = profile['rate']
        self.recorder, source = capture_source(config)
        self.pipeline = Gst.parse_launch(source +
            f'rtph264pay name=video_packetizer mtu={RTP_MTU} aggregate-mode=zero-latency config-interval=-1 pt=96 ! '
            'application/x-rtp,media=video,encoding-name=H264,payload=96,'
            'packetization-mode=(string)1,level-asymmetry-allowed=(string)1 ! '
            'webrtcbin name=peer bundle-policy=max-bundle latency=0')
        self.pipeline.connect('deep-element-added', configure_retransmission_history)
        self.peer = self.pipeline.get_by_name('peer')
        # webrtcbin defaults do-nack to false. After an RTP packet loss the
        # receiver then cannot repair the H.264 reference chain until another
        # keyframe, which visibly freezes replacement streams. Enable RTX/NACK
        # before creating the offer, including the transceiver made by parse_launch.
        self.peer.connect('on-new-transceiver', lambda _, transceiver: transceiver.set_property('do-nack', True))
        transceiver = self.peer.emit('get-transceiver', 0)
        require(transceiver is not None)
        transceiver.set_property('do-nack', True)
        self.video_timestamp = None
        self.telemetry = MediaTelemetry(os.environ.get('TMPDIR'))
        self.telemetry.start()
        self.pipeline.get_by_name('video_parser').get_static_pad('src').add_probe(
            Gst.PadProbeType.BUFFER, self.timestamp_video)
        self.peer.connect('on-ice-candidate', lambda _, line, candidate: self.emit({'type': 'candidate', 'line': line, 'candidate': candidate}))
        self.peer.connect('notify::connection-state', self.connection_state)
        bus = self.pipeline.get_bus()
        bus.add_signal_watch()
        bus.connect('message::error', self.pipeline_error)
        bus.connect('message::eos', lambda *_: self.fail('recorder_eos'))
        self.channel = None
        threading.Thread(target=self.control_worker, daemon=True).start()
        GLib.timeout_add(200, self.check_recorder)

    def timestamp_video(self, _pad, info):
        # Raw H.264 carries no container timestamps. fdsrc timestamps byte
        # reads, which can contain several frames; h264parse then emits NONE
        # for later frames in the same read. RTP must timestamp complete access
        # units, rather than reusing the previous byte chunk's timestamp.
        buffer = info.get_buffer()
        telemetry = getattr(self, 'telemetry', None)
        if telemetry is not None:
            telemetry.record(buffer.get_size(), not buffer.has_flags(Gst.BufferFlags.DELTA_UNIT))
        clock = self.pipeline.get_clock()
        if clock is not None:
            now = max(0, clock.get_time() - self.pipeline.get_base_time())
            duration = Gst.SECOND // getattr(self, 'video_rate', 60)
            # Keep one continuous encoder timeline across ICE negotiation.
            # The first downstream push may block until DTLS is ready; jumping
            # to wall time afterward makes the receiver queue that entire gap.
            timestamp = now if self.video_timestamp is None else self.video_timestamp + duration
            buffer.pts = timestamp
            buffer.dts = timestamp  # baseline encoder has no reordered B frames
            buffer.duration = duration
            self.video_timestamp = timestamp
        return Gst.PadProbeReturn.OK

    def check_recorder(self):
        code = self.recorder.poll()
        if code is not None:
            self.fail('recorder_exit', recorder_exit=code)
            return False
        return True

    def emit(self, value):
        data = json.dumps(value, separators=(',', ':')).encode() + b'\n'
        require(len(data) <= LIMIT)
        with self.stdout_lock:
            sys.stdout.buffer.write(data)
            sys.stdout.buffer.flush()

    def pipeline_error(self, _bus, message):
        error, _debug = message.parse_error()
        self.fail('pipeline_error', gst_code=int(error.code))

    def fail(self, reason='unknown', recorder_exit=None, gst_code=None):
        with self.failure_lock:
            if self.failed or self.closed:
                return
            self.failed = True
        self.telemetry.record_failure(reason, recorder_exit, gst_code)
        self.emit({'type': 'state', 'state': 'failed'})
        self.loop.quit()

    def connection_state(self, *_):
        state = self.peer.get_property('connection-state')
        if state == GstWebRTC.WebRTCPeerConnectionState.FAILED:
            self.fail('transport_failed')
        elif state == GstWebRTC.WebRTCPeerConnectionState.CONNECTED:
            self.emit({'type': 'state', 'state': 'connected'})

    def start(self):
        if self.pipeline.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
            self.fail('pipeline_start_failed')
            return False
        self.channel = self.peer.emit('create-data-channel', 'control', None)
        require(self.channel is not None)
        self.channel.connect('on-message-data', lambda _, payload: self.control(payload.get_data() if payload else b''))
        self.channel.connect('on-message-string', lambda _, payload: self.control((payload or '').encode()))
        self.emit({'type': 'ready', 'video_quality_profile': self.video_quality_profile})
        self.peer.emit('create-offer', None, Gst.Promise.new_with_change_func(self.offer, None, None))
        return False

    def offer(self, promise, *_):
        reply = promise.get_reply()
        if reply is None or not reply.has_field('offer'):
            self.fail('offer_failed')
            return
        description = reply.get_value('offer')
        local = Gst.Promise.new()
        self.peer.emit('set-local-description', description, local)
        local.interrupt()
        self.emit({'type': 'offer', 'sdp': description.sdp.as_text()})

    def receive(self, message):
        try:
            if message.get('type') == 'answer':
                require(not self.answered and isinstance(message.get('sdp'), str) and 0 < len(message['sdp']) <= 65536)
                self.answered = True
                result, sdp = GstSdp.SDPMessage.new_from_text(message['sdp'])
                require(result == GstSdp.SDPResult.OK)
                answer = GstWebRTC.WebRTCSessionDescription.new(GstWebRTC.WebRTCSDPType.ANSWER, sdp)
                self.peer.emit('set-remote-description', answer, Gst.Promise.new_with_change_func(self.answer_applied, None, None))
            else:
                require(message.get('type') == 'candidate' and type(message.get('line')) is int and 0 <= message['line'] <= 15)
                candidate = message.get('candidate')
                require(isinstance(candidate, str) and len(candidate) <= 4096 and not any(c in candidate for c in '\r\n\0'))
                if candidate:
                    with self.candidate_lock:
                        if not self.remote:
                            require(len(self.candidates) < 256)
                            self.candidates.append((message['line'], candidate))
                            return False
                    self.peer.emit('add-ice-candidate', message['line'], candidate)
        except Exception:
            self.fail('signaling_invalid')
        return False

    def answer_applied(self, promise, *_):
        reply = promise.get_reply()
        if promise.wait() != Gst.PromiseResult.REPLIED or reply is not None and reply.has_field('error'):
            self.fail('answer_failed')
            return
        with self.candidate_lock:
            self.remote = True
            candidates, self.candidates = self.candidates, []
        for line, candidate in candidates:
            self.peer.emit('add-ice-candidate', line, candidate)

    def acknowledge(self, request_id, status):
        if self.channel and self.channel.get_property('ready-state') == GstWebRTC.WebRTCDataChannelState.OPEN:
            data = json.dumps({'type': 'control-result', 'id': request_id, 'status': status}).encode()
            self.channel.emit('send-data', GLib.Bytes.new(data))

    def control(self, data):
        try:
            # JSON escaping can expand an input body containing 4 KiB of text.
            require(0 < len(data) <= 16 * 1024)
            request = json.loads(data)
            request_id = request['id']
            require(type(request_id) is int and self.last_id < request_id <= 9007199254740991)
            self.last_id = request_id
            require(request['path'] == '/input' and isinstance(request['body'], dict))
            try:
                superseded = self.control_queue.submit(request_id, request['body'])
                if superseded is not None:
                    self.acknowledge(superseded, 202)
            except queue.Full:
                self.acknowledge(request_id, 503)
        except Exception:
            self.fail()

    def control_worker(self):
        while True:
            request_id, body = self.control_queue.get()
            self.acknowledge(request_id, self.local_input.apply(body))

    def close(self):
        with self.failure_lock:
            self.closed = True
        self.pipeline.set_state(Gst.State.NULL)
        self.telemetry.close()
        self.local_input.close()
        self.recorder.kill()
        self.recorder.wait(timeout=2)


def main():
    Gst.init(None)
    config = read_message()
    require(config and config.get('protocol') == 1)
    loop = GLib.MainLoop()
    try:
        worker = Worker(config, loop)
    except Exception:
        diagnostic = MediaTelemetry(os.environ.get('TMPDIR'))
        try:
            diagnostic.record_failure('worker_setup')
            diagnostic.publish()
        except (OSError, ValueError):
            pass
        finally:
            diagnostic.close()
        sys.stdout.buffer.write(b'{"type":"state","state":"failed"}\n')
        sys.stdout.buffer.flush()
        raise SystemExit(1)

    def read_signals():
        try:
            while True:
                message = read_message()
                if message is None:
                    break
                GLib.idle_add(worker.receive, message)
        finally:
            GLib.idle_add(loop.quit)

    threading.Thread(target=read_signals, daemon=True).start()
    signal.signal(signal.SIGTERM, lambda *_: loop.quit())
    GLib.idle_add(worker.start)
    try:
        loop.run()
    finally:
        worker.close()


if __name__ == '__main__':
    main()
