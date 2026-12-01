# DiSSCo Name Usage Searcher

Taxonomic resolution of DiSSCo Digital Specimens against the
[Catalogue of Life](https://www.catalogueoflife.org/).
The matching itself is done by GBIF's [matching-ws](https://github.com/gbif/matching-ws), which runs
as a separate service; this application connects RabbitMQ to matching-ws and maps the results onto
the Digital Specimen.

## Flow

- Consumes Digital Specimen events from a RabbitMQ queue, in batches. We could run multiple batches in parallel as the
  matching-ws is capable of handling this.
- Only specimens with a biological topic discipline are resolved; geological and
  extraterrestrial specimens are passed on unchanged.
- For every taxon identification a query is built from the scientific name (or the accepted name
  usage when the scientific name is empty or blank), authorship, epithets, rank and classification.
  An identification is only matched when all its taxon identifications have a name.
- Specimens that already contain a Catalogue of Life identification (every `dwc:taxonID` starts
  with `https://www.catalogueoflife.org/data/taxon/`) are not matched again; their identifications
  are left unchanged.
- All queries of a batch are sent to the matching-ws batch endpoint (`POST /v2/species/match`, at
  most 1000 queries per call).
- The source identifications are never changed, apart from the preferred flag (see below). See
  [Identifications](#identifications) for what is added.
- A link to the Catalogue of Life taxon is added as an entity relationship (`hasCOLID`), unless the
  specimen already has one for the same taxon.
- The specimen name and topic discipline are updated from the accepted identification: the only
  identification, or else the first with `ods:isVerifiedIdentification` set to `true`.
- The updated event is published to the next RabbitMQ exchange.

## Identifications

When every taxon identification of an identification has a confident match (match type `EXACT`
or `VARIANT`), a new Catalogue of Life identification is added after the existing ones. Other
match types (`HIGHERRANK`, `NONE`, etc.) are ignored: the specimen keeps only its source
identification. An identification with several taxon identifications results in one new
identification with the same number of taxon identifications.

The new identification:

- copies all attributes of the source identification (`@id`, type, identification ID, type
  status, verbatim identification, date identified, remarks, qualifier, agents and citations),
  except the taxonomy;
- gets one taxon identification per match, filled with the accepted usage from matching-ws:
  `dwc:taxonID` (the COL taxon URI), scientific name, HTML label, authorship, rank, taxonomic
  status, epithets and classification. The year of publication is parsed from the authorship with
  the GBIF name parser;
- gets this service as an extra agent (`ods:hasAgents`, role `taxon-resolver`).

The preferred flag (`ods:isVerifiedIdentification`) moves to the new identification when the
source identification was preferred: its flag is `true`, or it is empty and it is the only
identification of the specimen. The new identification is then
`true` and the source identification becomes `false`. Otherwise the new identification gets the
same flag as the source and the source is left unchanged.

## Error handling

Requests to matching-ws are retried on a server error (5xx) or an I/O error such as a timeout,
by default up to 3 times with an increasing delay (2, 4 and 8 seconds). Client errors (4xx, e.g.
an unknown rank) are not retried. When the request still fails, the whole batch fails and
RabbitMQ redelivers it; after the delivery limit of the queue the broker moves the messages to the
dead letter queue (configured on the broker, see the deployment repository).

## matching-ws

GBIF publishes matching-ws images that already contain an index, for example of the COL eXtended
Release:

```
docker run --rm -d --name matching-ws -p 8090:8080 \
  --memory=4g \
  -e JVM_OPTIONS="-Xms1g -Xmx2560m -XX:+UseZGC -XX:+ParallelRefProcEnabled -XX:+AlwaysPreTouch -XX:+UnlockExperimentalVMOptions" \
  docker.gbif.org/matching-ws:xcol-amd64-316691-20261103-114436
```

Pin the image tag: the tag determines the COL release (and therefore the taxon keys).
4 GB of memory for the matching-ws container is enough with `-Xmx2560m` (tested with 8 parallel
batches of 500 queries: peak 2.9 GB).

## Properties

```
# matching-ws
matching-api.endpoint=# Base URL of matching-ws, e.g. http://localhost:8090 (required)
matching-api.time-out-in-sec=# Read timeout for a matching request. Default 60
matching-api.connect-time-out-in-sec=# Connect timeout. Default 5
matching-api.max-retries=# Retries on a 5xx or I/O error. Default 3
matching-api.retry-delay-in-sec=# Delay before the first retry, doubled for each next retry. Default 2

# RabbitMQ
spring.rabbitmq.host=# The RabbitMQ host
spring.rabbitmq.username=# The RabbitMQ username
spring.rabbitmq.password=# The RabbitMQ password
rabbitmq.queue-name=# Queue to consume from. Default nu-search-queue
rabbitmq.batch-size=# Number of messages per batch. Default 500
rabbitmq.concurrent-consumers=# Number of consumers. Default 1
rabbitmq.exchange-name=# Exchange to publish the processed events to. Default digital-specimen-exchange
rabbitmq.routing-key-name=# Routing key for the processed events. Default digital-specimen

# Application (used as agent on the entity relationship)
application.name=# Default DiSSCo Name Usage Search Service
application.pid=# Default https://doi.org/10.5281/zenodo.14380476
```

## License

This project is licensed under Apache License 2.0 - see the [LICENSE](LICENSE) file for details.
