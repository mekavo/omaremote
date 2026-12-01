#!/usr/bin/env python3
"""Lease-bound private compositor IPC client; not installed/enabled by the host.

No network, passwords, logging or automatic retry of input. The caller supplies
an independently verified compositor PID and instance socket under its runtime.
"""
import array
import os
from pathlib import Path
import select
import socket
import stat
import struct
import threading

HEADER=struct.Struct('<4sBBHQQ48s')
REPLY=struct.Struct('<4sBBHQQ')


class PrivateControlError(RuntimeError):
    def __init__(self,status=0):
        self.status=status
        super().__init__('Private desktop control unavailable' if not status else f'Private desktop request rejected ({status})')


class PrivateControl:
    def __init__(self,path,compositor_pid):
        self._socket=None;self._pidfd=None;self._lock=threading.Lock()
        self._creator=os.getpid();self.epoch=0;self._sequence=0;self._lease=None;self._pending=None
        try:
            runtime=Path(os.environ['XDG_RUNTIME_DIR']);path=Path(path)
            if not path.is_absolute() or not path.is_relative_to(runtime) or '..' in path.parts or type(compositor_pid) is not int or compositor_pid<=1:
                raise PrivateControlError()
            info=runtime.lstat()
            if not stat.S_ISDIR(info.st_mode) or info.st_uid!=os.getuid() or stat.S_IMODE(info.st_mode)!=0o700:raise PrivateControlError()
            for entry in (path.parent,*path.parent.parents):
                if not entry.is_relative_to(runtime):break
                info=entry.lstat()
                if not stat.S_ISDIR(info.st_mode) or info.st_uid!=os.getuid() or info.st_mode&0o022:raise PrivateControlError()
            info=path.lstat()
            if not stat.S_ISSOCK(info.st_mode) or info.st_uid!=os.getuid() or stat.S_IMODE(info.st_mode)!=0o600:raise PrivateControlError()
            self._pidfd=os.pidfd_open(compositor_pid)
            self._socket=socket.socket(socket.AF_UNIX,socket.SOCK_SEQPACKET|socket.SOCK_CLOEXEC)
            self._socket.settimeout(3);self._socket.connect(str(path))
            pid,uid,_=struct.unpack('3i',self._socket.getsockopt(socket.SOL_SOCKET,socket.SO_PEERCRED,12))
            if uid!=os.getuid() or pid!=compositor_pid:raise PrivateControlError()
            self._alive()
            status,epoch=self._read(0,0)
            if status!=100 or epoch!=0:raise PrivateControlError()
        except Exception:
            self.close();raise PrivateControlError() from None
    def _alive(self):
        if os.getpid()!=self._creator or self._socket is None or self._pidfd is None or select.select([self._pidfd],[],[],0)[0]:raise PrivateControlError()
    def _read(self,operation,sequence):
        raw,ancillary,flags,_=self._socket.recvmsg(REPLY.size+1,socket.CMSG_SPACE(8*4))
        for level,kind,data in ancillary:
            if level==socket.SOL_SOCKET and kind==socket.SCM_RIGHTS:
                fds=array.array('i');fds.frombytes(data[:len(data)//fds.itemsize*fds.itemsize])
                for fd in fds:os.close(fd)
        if len(raw)!=REPLY.size or ancillary or flags&(socket.MSG_TRUNC|socket.MSG_CTRUNC):raise PrivateControlError()
        magic,version,op,status,epoch,ack=REPLY.unpack(raw)
        if magic!=b'OMPR' or version!=1 or op!=operation or ack!=sequence:raise PrivateControlError()
        return status,epoch
    def _exchange(self,operation,body=b''):
        self._alive()
        if self._lease is None or (operation!=1 and self.epoch==0):raise PrivateControlError(409)
        self._sequence+=1
        if self._sequence>=2**64:
            self.close();raise PrivateControlError()
        frame=HEADER.pack(b'OMPC',1,operation,0,self.epoch,self._sequence,self._lease)+body
        try:
            if self._socket.send(frame)!=len(frame):raise PrivateControlError()
            status,epoch=self._read(operation,self._sequence)
            if status not in (200,204):raise PrivateControlError(status)
            if operation==1 and status==200:
                if epoch<=0:raise PrivateControlError()
                self.epoch=epoch
            elif operation==15 and status==204:
                if self._pending is None or epoch!=self.epoch+1:raise PrivateControlError()
                self.epoch=epoch;self._lease=self._pending;self._pending=None
            elif epoch!=self.epoch:raise PrivateControlError()
            return status
        except PrivateControlError as error:
            if not error.status:self.close()
            raise
        except Exception:
            self.close();raise PrivateControlError() from None
    def begin(self,output,lease):
        if not isinstance(output,str) or len(output)!=42 or not output.startswith('OMAREMOTE-') or any(c not in '0123456789abcdef' for c in output[10:]):raise PrivateControlError(400)
        if not isinstance(lease,str) or len(lease)!=48 or any(c not in '0123456789abcdef' for c in lease):raise PrivateControlError(400)
        with self._lock:
            if self._lease is not None:raise PrivateControlError(409)
            self._lease=lease.encode('ascii')
            return self._exchange(1,output.encode('ascii'))
    def heartbeat(self):
        with self._lock:return self._exchange(2)
    def ready(self):
        with self._lock:return self._exchange(5)
    def prepare_resize(self,width,height,scale,lease):
        if any(type(v) is not int for v in (width,height,scale)) or not 200<=width<=2560 or not 200<=height<=2560 or width%2 or height%2 or width*height>4096000 or not 100<=scale<=200 or (width*100)%scale or (height*100)%scale:raise PrivateControlError(400)
        if not isinstance(lease,str) or len(lease)!=48 or any(c not in '0123456789abcdef' for c in lease):raise PrivateControlError(400)
        with self._lock:
            if self._pending is not None:raise PrivateControlError(409)
            result=self._exchange(14,lease.encode('ascii')+struct.pack('<III',width,height,scale));self._pending=lease.encode('ascii');return result
    def commit_resize(self):
        with self._lock:return self._exchange(15)
    def pointer(self,x,y,buttons=0):
        if any(type(value) is not int for value in (x,y,buttons)) or not 0<=x<=32767 or not 0<=y<=32767 or not 0<=buttons<=31:raise PrivateControlError(400)
        with self._lock:return self._exchange(4,struct.pack('<IIB',x,y,buttons))
    def scroll(self,steps):
        if type(steps) is not int or steps==0 or not -120<=steps<=120:raise PrivateControlError(400)
        with self._lock:return self._exchange(6,struct.pack('<i',steps))
    def key(self,code,modifiers=0):
        if type(code) is not int or type(modifiers) is not int or not 0<=code<=65535 or not 0<=modifiers<=15:raise PrivateControlError(400)
        with self._lock:return self._exchange(7,struct.pack('<HB',code,modifiers))
    def text(self,value):
        if not isinstance(value,str) or not 1<=len(value)<=128 or any((ord(c)<32 and c not in '\r\n\t') or 0x7f<=ord(c)<=0x9f or 0xd800<=ord(c)<=0xdfff for c in value):raise PrivateControlError(400)
        with self._lock:return self._exchange(8,value.encode('utf-8'))
    def end(self):
        with self._lock:
            try:return self._exchange(3)
            finally:self.close()
    def close(self):
        if self._socket is not None:self._socket.close();self._socket=None
        if self._pidfd is not None:os.close(self._pidfd);self._pidfd=None
    def __enter__(self):return self
    def __exit__(self,*args):self.close()
