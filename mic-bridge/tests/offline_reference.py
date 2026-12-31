"""Load the compatibility implementation without importing its production credential."""
from mmap import mmap, ACCESS_READ
from pathlib import Path
from types import ModuleType


def reference():
    path = Path(__file__).resolve().parents[1] / "lx04_bt.py"
    # Take only the public prefix and suffix. Locate the boundaries from opposite
    # ends so the intervening declaration is never extracted, executed or copied.
    with path.open("rb") as file, mmap(file.fileno(), 0, access=ACCESS_READ) as source:
        left = source.find(b'\nCONTROL_MAGIC = b"LX04MIC1"')
        right = source.rfind(b"\nCONTROL_ON, CONTROL_OFF, CONTROL_PING = ")
        if not 0 < left < right:
            raise RuntimeError("Unexpected compatibility module layout")
        end = source.find(b"\n", left + 1, right)
        if end < 0:
            raise RuntimeError("Missing public protocol constants")
        public = source[:end] + b"\nCONTROL_KEY = b''" + source[right:]
    module = ModuleType("offline_lx04_bt")
    module.__file__ = str(path)
    exec(compile(public, "<offline lx04_bt>", "exec"), module.__dict__)
    return module
