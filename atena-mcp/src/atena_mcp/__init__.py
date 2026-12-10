"""Atena Hub bridge for Jarvis, exposed over MCP.

The hub is the meeting point between the Atena apps: notes live in Jotter, the
agenda lives in Agenda, and the hub stores both. Jarvis has no business opening
those SQLite files, so every read and write here goes through the hub's HTTP
API — same contract the phone and the desktop use.
"""

__version__ = "0.1.0"
