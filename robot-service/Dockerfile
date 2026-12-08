# pull official base image
FROM python:3.15-slim@sha256:08a4c22c92b79ec821a7ad49768480039ee5b7accac3955228e75366e30abc8e

# Add gcc for python libraries and add media-types to support extra mime-types in python
# Issue #159: no unpinned pip self-upgrade (the digest-pinned base
# image's pip is the reproducible one) and no apt recommends/lists
# left in the layer. apt package versions still float with the base
# image digest, which Dependabot tracks.
RUN apt-get update \
 && apt-get install -y --no-install-recommends gcc media-types \
 && rm -rf /var/lib/apt/lists/*

RUN mkdir /var/files \
 && groupadd --gid 10001 app \
 && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin app \
 && chown app:app /var/files

# set working directory
WORKDIR /code

# setting UTF-8 locale for python3
ENV LC_ALL C.UTF-8
ENV LANG C.UTF-8

# install app dependencies
COPY requirements.txt requirements.txt
RUN pip install --no-cache-dir -r requirements.txt

# add app
COPY . ./
RUN chmod +x /code/docker-entrypoint.sh && cp /code/docker-entrypoint.sh /docker-entrypoint.sh

# start app
# No --preload: app import starts Kafka consumer threads and DB pools;
# loading in the master before fork can deadlock worker boot (threads do
# not survive fork, inherited locks/connections do). Load in the worker.
# Workers stay at 1 (#247): rate-limit state is in-process and app
# import runs migrations/orphan sweep/admin seed, so a second worker
# would double every quota and race startup init. The GIL stall is
# handled instead by scanning jars in a child process pool
# (JAR_SCAN_WORKERS, infra/scanner.py) and 8 threads: threads waiting
# on scans, scrypt, or jar-download I/O do not hold the GIL, so a
# login/upload burst no longer starves downloads. Raising --workers
# needs shared (DB/Redis) rate-limit state plus single-run startup.
ENTRYPOINT ["/docker-entrypoint.sh"]
CMD ["gunicorn", "-b=0.0.0.0:8080", "--timeout=60", "--workers=1", "--threads=8", "robot_service.app:app"]

EXPOSE 8080
