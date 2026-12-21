"""Small stand-ins for the terminal-UI helpers this APK does not ship."""


def escape(text: str) -> str:
    """Leave ``[`` inert in a Rich-style status line."""
    return str(text).replace("[", "\\[")
