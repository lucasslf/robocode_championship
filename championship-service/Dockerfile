# pull official base image
FROM python:3.13-slim@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7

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
ENTRYPOINT ["/docker-entrypoint.sh"]
CMD ["gunicorn", "-b=0.0.0.0:8081", "--timeout=60", "--workers=1", "--threads=4", "championship_service.app:app"]

EXPOSE 8081
