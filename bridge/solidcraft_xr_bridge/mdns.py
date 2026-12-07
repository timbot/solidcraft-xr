from __future__ import annotations

import shutil
import socket
import subprocess


def get_local_hostname() -> str:
    try:
        out = subprocess.check_output(["scutil", "--get", "LocalHostName"], text=True).strip()
        if out:
            return out
    except Exception:
        pass
    return socket.gethostname().split(".")[0]


def get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"


class BonjourAdvertiser:
    """Advertises _solidcraft-xr._tcp. on the local network using macOS dns-sd."""

    SERVICE_TYPE = "_solidcraft-xr._tcp"

    def __init__(self, port: int, instance_name: str | None = None) -> None:
        self.port = port
        self.hostname = get_local_hostname()
        self.instance_name = instance_name or f"{self.hostname} SolidCraft XR"
        self._proc: subprocess.Popen[bytes] | None = None

    def start(self) -> bool:
        dns_sd = shutil.which("dns-sd")
        if not dns_sd:
            return False
        self.stop()
        self._proc = subprocess.Popen(
            [
                dns_sd,
                "-R",
                self.instance_name,
                self.SERVICE_TYPE,
                "local",
                str(self.port),
                "version=1",
                f"host={self.hostname}.local",
                f"ip={get_lan_ip()}",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        return True

    def stop(self) -> None:
        if self._proc is not None:
            try:
                self._proc.terminate()
                self._proc.wait(timeout=2)
            except Exception:
                try:
                    self._proc.kill()
                except Exception:
                    pass
            self._proc = None
