#!/usr/bin/python3 -I
# Asks nop to save a file for a private session, whose own disk is read-only. nop asks the user.
import os, socket, sys

if len(sys.argv) != 3:
    sys.exit("usage: nop-save NEW_FILE DESTINATION")
try:
    with open(sys.argv[1], "rb") as file:
        content = file.read()
    with socket.socket(socket.AF_UNIX) as nop:
        nop.connect("/run/nop-save.sock")
        nop.sendall(os.fsencode(os.path.abspath(sys.argv[2])) + b"\0" + content)
        nop.shutdown(socket.SHUT_WR)
        answer = b"".join(iter(lambda: nop.recv(65536), b""))
except OSError as error:
    sys.exit(f"nop-save: {error}")
if not answer:
    sys.exit("nop-save: nop did not answer")
print(answer[1:].decode())
sys.exit(answer[:1] != b"0")
