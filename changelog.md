# Change Log
This file contains all the notable changes done to the Ballerina MQTT package through the releases.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- Observability for event integrations: the `event_total`, `event_bytes_transferred_total`, `event_inprogress` and `event_links_active` metrics for clients and listeners, the connector's tags on the runtime's own client and handler metrics and spans, W3C trace context in the MQTT 5 user properties of published messages, listener handler spans that continue the publisher's trace, and span links from `Caller->complete()` and from messages taken from a client stream to the messages they concern

  - A QoS 0 message has no acknowledgement and is counted settled (`accepted`) on delivery. Without manual acknowledgements, the MQTT client acknowledges a message when the handler returns, even when the handler returned an error or panicked, so such a message is counted `accepted` too
  - The `Client:receive` span records a message being taken from a client stream and has no duration; it is not a latency measure
  - `Caller->complete()` still sends the acknowledgement on a separate thread after it returns, so its outcome is on a child span, `Caller:acknowledge`
  - When the connection drops, messages handed out on it and not acknowledged are counted `released`
  - `destination.template` is the matching subscribed topic filter for received messages, but the topic itself for published ones: publishing to topics that contain ids (`devices/<id>/telemetry`) creates one series per topic

### Changed
- Build against Ballerina 2201.14.2 and Java 25, needed for span links. The module now needs Ballerina 2201.14.2 or later
- Call listener service methods from a new virtual thread per message, waited for in order, so every handler span continues its publisher's trace

## [1.4.3] - 2026-10-08

### Changed
- Format the `Key Features` section of the README as a `###` heading for Connector Store discoverability
- Narrow the exceptions thrown by the TLS key store and trust store handling to `GeneralSecurityException` and `IOException`
- Upgrade Gradle to 9.5.1 and the Ballerina Gradle plugin to 4.0.0

## [1.4.2] - 2026-09-08

### Changed
- [[#9132] Updated Keywords and Reformat README for Connector Store Discoverability](https://github.com/ballerina-platform/ballerina-library/issues/9132)

## [1.4.1] - 2026-05-11

### Fixed

- [Allow onComplete method in the service declaration](https://github.com/ballerina-platform/ballerina-library/issues/7272)
- [Update bouncy castle version to `1.80`](https://github.com/ballerina-platform/ballerina-library/issues/7683)

## [1.1.1] - 2024-07-17

### Fixed
- [Fixed CVE-2024-29857 vulnerability](https://github.com/ballerina-platform/ballerina-library/issues/6624)

## [1.0.1] - 2024-06-12

### Fixed
- [Fixed CVE-2024-29857 vulnerability](https://github.com/ballerina-platform/ballerina-library/issues/6624)

## [1.0.0] - 2023-09-15

### Added
- [Add compiler plugin and codeactions](https://github.com/ballerina-platform/ballerina-standard-library/issues/4687)
- [Added support for native image builds](https://github.com/ballerina-platform/ballerina-standard-library/issues/4686)
- [Added support for request/response pattern](https://github.com/ballerina-platform/ballerina-standard-library/issues/4668)

### Changed
- [Make some of the Java classes proper utility classes](https://github.com/ballerina-platform/ballerina-standard-library/issues/4919)

## [0.0.1] - 2023-07-24
### Added
- [Introduce ballerina `mqtt` package](https://github.com/ballerina-platform/ballerina-standard-library/issues/4640)
