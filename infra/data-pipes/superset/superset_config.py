"""Superset settings the stack sets: metadata in the analytics Postgres, served behind nginx."""

import os

SECRET_KEY = os.environ["SUPERSET_SECRET_KEY"]
SQLALCHEMY_DATABASE_URI = os.environ["SQLALCHEMY_DATABASE_URI"]
ENABLE_PROXY_FIX = True
