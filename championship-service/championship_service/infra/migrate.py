"""Run versioned Alembic migrations to head at startup."""
import logging
from pathlib import Path
from alembic import command
from alembic.config import Config
logger = logging.getLogger(__name__)
def run_migrations(engine):
    root = Path(__file__).resolve().parents[2]
    cfg = Config(str(root / 'alembic.ini'))
    cfg.set_main_option('script_location', str(root / 'migrations'))
    cfg.set_main_option('sqlalchemy.url', engine.url.render_as_string(hide_password=False).replace('%','%%'))
    with engine.connect() as connection:
        cfg.attributes['connection'] = connection
        command.upgrade(cfg, 'head')
    logger.info('Database migrations at head')
