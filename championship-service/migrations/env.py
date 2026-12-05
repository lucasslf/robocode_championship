import os
from alembic import context
from sqlalchemy import engine_from_config, pool
config = context.config
url = config.get_main_option('sqlalchemy.url') or os.environ.get('CHAMPIONSHIP_DATABASE_URL')
if url:
    config.set_main_option('sqlalchemy.url', url.replace('%','%%'))
def run_migrations_offline():
    context.configure(url=url, literal_binds=True)
    with context.begin_transaction():
        context.run_migrations()
def run_migrations_online():
    connectable = config.attributes.get('connection')
    if connectable is not None:
        context.configure(connection=connectable)
        with context.begin_transaction():
            context.run_migrations()
        return
    engine = engine_from_config(config.get_section(config.config_ini_section), prefix='sqlalchemy.', poolclass=pool.NullPool)
    with engine.connect() as connection:
        context.configure(connection=connection)
        with context.begin_transaction():
            context.run_migrations()
if context.is_offline_mode():
    run_migrations_offline()
else:
    run_migrations_online()
