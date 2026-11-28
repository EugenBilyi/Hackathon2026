"""Session memory for the demo pipeline (ADR 0041).

Separate from the job store: SQLite keeps the job lifecycle, this package keeps
searchable session text with its own lifetime. No audio reaches it.
"""
