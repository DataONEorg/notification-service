# Notification Service

- **Authors**: Last, First (ORCID); ...
- **License**: [Apache 2](http://opensource.org/licenses/Apache-2.0)
- [Package source code on GitHub](https://github.com/DataONEorg/reponame)
- [**Submit Bugs and feature requests**](https://github.com/DataONEorg/reponame/issues)
- Contact us: support@dataone.org
- [DataONE discussions](https://github.com/DataONEorg/dataone/discussions)

Notification Service provides a notification system for datasets and portals, to notify both portal owners/editors and the community about events such as downloads, views, citations, derived products, new datasets added to a portal, reminders to update a portal, etc.

DataONE in general, and notification-service in particular, are open source, community projects. We [welcome contributions](./CONTRIBUTING.md) in many forms, including code, graphics, documentation, bug reports, testing, etc.

Use the [DataONE discussions](https://github.com/DataONEorg/dataone/discussions) to discuss these contributions with us.

## Documentation

### Table of Contents

- [API Usage Examples](#api-usage-examples)
  - [Interactive Web Page](#interactive-web-page)
  - [From the Command Line](#from-the-command-line)
- [Getting Started - Running Notification Service Yourself](#getting-started---running-notification-service-yourself)
- [Developer Guide](#developer-guide)
  - [Development build](#development-build)
  - [Local Environment](#local-environment)
  - [Running the Tests](#running-the-tests)
    - [Unit Tests](#unit-tests)
    - [Integration Tests](#integration-tests)
    - [Smoke Tests](#smoke-tests)
  - [Jakarta EE](#jakarta-ee)
- [Appendix 1: Building and Publishing the Container Images](#appendix-1-building-and-publishing-the-container-images)
- [Appendix 2: Building and Running on a Localhost Web Application Server](#appendix-2-building-and-running-on-a-localhost-web-application-server)

Documentation is a work in progress, and can be found here in the README

## API Usage Examples

### Interactive Web Page
You can try out API queries on the interactive web page at: `${BASE_URL}/notifications`

Example, for the instance running on the NCEAS dev cluster:
- https://notifications.test.dataone.org/notifications
- JWT token: > - Enter it using the `Authorize 🔒 ` button in the web UI

> [!TIP]
> You can get an auth token by logging into a metacat instance that uses the same CN as the installation being tested, and going to `My Profile > Settings > Authentication Token`. For example:
> - If it's a Production notification service, it should use `https://cn.dataone.org/cn/v2`; get a token from any prod metacat, e.g. [arcticdata.io](https://arcticdata.io/catalog)
> - If it's a test/development notification service, it will likely use  `https://cn-stage-2.test.dataone.org/cn/v2`; get a token from the [nceas dev metacat](https://dev.nceas.ucsb.edu/data)
> - If you are deploying via the values-rancher-desktop-ns-example.yaml file, the auth link is 'https://cn-sandbox.test.dataone.org/cn/v2'; get a token from [cn-sandbox](https://search-sandbox.test.dataone.org/)

### From the Command Line

Example API interactions, using curl:

```shell
# BASE_URL: the base URL of the notification service instance you're using
BASE_URL="https://notifications.test.dataone.org"

# TOKEN: a valid JWT token from the CN used by the installation under test (see Tip above)
TOKEN="your-jwt-token-here"

# Subscribe user authenticated with jwt $TOKEN, to update-notifications for
# the dataset identified by {pid}
#
$ curl --request POST "${BASE_URL}/notifications/v1/datasetChanges/{pid}" \
       --header "Authorization: Bearer $TOKEN"  |  jq

# Get a list of subscriptions for user authenticated with jwt $TOKEN:
#
$ curl --request GET "${BASE_URL}/notifications/v1/datasetChanges" \
       --header "Authorization: Bearer $TOKEN"  |  jq

# Unsubscribe user authenticated with jwt $TOKEN, from notifications for the
# dataset identified by {pid}
#
$ curl --request DELETE "${BASE_URL}/notifications/v1/datasetChanges/{pid}" \
       --header "Authorization: Bearer $TOKEN"  |  jq
```

## Getting Started - Running Notification Service Yourself

The simplest way to try out the notification service is to use the Helm chart to deploy in a Kubernetes ("K8s") cluster - see the [Helm Chart README](helm/README.md).

(It is also possible to run locally on your development machine (see [Appendix 2](#appendix-2-building-and-running-on-a-localhost-web-application-server)), although this approach is not well tested or supported.)

## Configuring Email Notifications

MetacatUI users can "Watch" or subscribe to different types of changes. The available list of change events is defined in [`SubscriptionResourceType`](ns-common/src/main/java/org/dataone/notifications/resource/SubscriptionResourceType.java). For example, `datasetChanges` is a resource type that allows users to subscribe to notifications about changes to a dataset.

Each configured resource type must have a non-blank email `subject` and `body` template defined in the Helm chart values.yaml file (or in the YAML configuration for non-Helm deployments). The templates can include placeholders that will be replaced with actual values when the email is sent. The supported placeholders are listed in the `nsconsumer.notifiers.email.templates` section of the values.yaml file.

If you need to limit email attempts per day, you can set `nsconsumer.notifiers.email.dailyLimit` to a positive integer. An empty value disables the limit. When the quota is exhausted, the consumer requeues unacknowledged messages and pauses its entire queue subscription until midnight UTC. However - note the limit is also reset on process restart (or pod restart in k8s) - so should not be relied upon for mission-critical rate limiting.

For non-Helm deployments, set `ns.messaging.notifiers.email.dailyLimit` in the YAML configuration or set `NS_MESSAGING_NOTIFIERS_EMAIL_DAILYLIMIT` in the environment. Configure template values under `ns.messaging.notifiers.email.templates.<resourceType>` in YAML.

## Developer Guide

This section is for developers who want to build, modify, or test the application, or run it locally on their development machine.

### Development build

This is a java application, built using the Maven build tool, and deployed either on a local machine or in a docker container on a Kubernetes Cluster (deployed using helm).

> [!TIP]
> You do not need to build the helm chart or container images yourself, as they are already built and published to the [GitHub Container Registry (GHCR)](https://github.com/orgs/DataONEorg/packages?repo_name=notification-service) each time changes are pushed to GitHub, by [this GitHub Action](.github/workflows/ci-pipeline.yaml).
>
> See [Appendix 1](#appendix-1-building-and-publishing-the-container-images) for instructions on how to build and publish the image manually, if you wish to do so.

> [!WARNING]
> On all branches except `main`, the GitHub Action build will fail unless the Helm Chart version (set in `helm/Chart.yaml`) either starts with `0.x.y` or includes a suffix (e.g. `1.2.3-develop`). This is to prevent official tagged versions being overwritten by development builds.
>
> Suggested approach: use `x.y.z-rc` (where `-rc` denotes "release candidate") on `develop`, then when the GH action build has passed, change it to `x.y.z`, merge to main, then tag it. Your official release version chart and images should then be created automatically). Finally, change `develop` to something like `x.y.n-snapshot`


### Local Environment

**Prerequisites:**
The build and tests require:
1.  Java 25. It can be downloaded from [Adoptium](https://adoptium.net/temurin/releases?version=25&os=any&arch=any). You can also set Java 25 as the default for only the current directory, using the simple, lightweight [jenv](https://www.jenv.be/) tool. This allows you to set global and local Java versions, and switch between them easily.
2. [Maven v3.9+](https://maven.apache.org/download.cgi).

```shell
$ mvn clean package  [ -DskipTests ]
```

### Running the Tests

The tests and their resources all reside in the `src/test/java` directory. They fall into three categories, and it is important to distinguish between them and adhere to their respective conventions:

#### Unit Tests

Unit tests are intended to test **individual classes and methods**.

> [!IMPORTANT]
> Unit tests must have all their dependencies mocked out. They should **NEVER** require a running instance of the application, or other components like a database.

Unit tests are named `*Test.java`, and are run using the Maven `test` goal:

```shell
mvn clean test
```

#### Integration Tests

Integration tests are intended to test **the integration and interactions of multiple classes or modules**.

> [!IMPORTANT]
> Integration tests should **NEVER** require a running instance of the application (See [Smoke Tests](#smoke-tests)). They may, however, rely on other components (such as a database), which are provided and managed by the test framework. (For example, see [TestUtils::getTestDb](ns-web-api/src/test/java/org/dataone/notifications/util/TestUtils.java), which uses [TestContainers](https://www.testcontainers.org/)). This enables the test suite to be self-contained, so it will run in CI/CD pipelines.

Integration tests are named `*IT.java`, and are run using the Maven `verify` goal (which also runs the unit tests first):

```shell
mvn clean verify
```

#### Smoke Tests

Smoke tests are intended to be **executed against a running instance of the application** (e.g. in production), to verify that it is working as expected, after installation or upgrade.

Smoke tests are named `*SmokeIT.java`, and are run using the Maven `verify` goal, with the following additional command-line args:
- `-PsmokeTest`: this tells Maven to run only the smoke tests.
- `-DBASE_URL`: the base URL of the notification service instance you're using
- `-DTOKEN`: a valid JWT token from the CN used by the installation under test (see [API Usage Examples](#api-usage-examples) for details of how to get a token)

```shell
# Can set this as an environment variable, to maintain secrecy:
export TOKEN="your-jwt-token-here"

mvn verify -PsmokeTest -DBASE_URL="https://notifications.test.dataone.org" -DTOKEN="$TOKEN"
```

### Jakarta EE
Notification Service uses the Jakarta EE framework. Jakarta EE is the latest version of what was formerly Oracle's Java Enterprise Edition (originally J2EE). It has now been moved to the Eclipse Foundation, where it is maintained as open source software.

Here are some useful links for those unfamiliar with Jakarta EE:
- [Jakarta EE 10](https://jakarta.ee/release/10/)
- [Jakarta EE 10 API](https://jakarta.ee/specifications/platform/10/apidocs/)
- [Jakarta EE REST Service
  Tutorial](https://jakarta.ee/learn/starter-guides/how-to-build-a-restful-web-service/)

## Appendix 1: Building and Publishing the Container Images

1. First package the application using maven, which will create the necessary war and jar files:

    ```shell
    $ mvn clean package  [ -DskipTests ]
    ```

2. Then set the following environment variables:

    ```shell
    # Set the tag for the image
    TAG="feature5"
    # Set the version - this must match the version in the built jar file's name, which is set in the pom.xml file.
    NS_VERSION="1.0.0-SNAPSHOT"
    # Set the platform for the build.
    # "linux/amd64" is compatible with most cloud providers and Kubernetes clusters.
    # "linux/arm64" is compatible with Apple M-series chips.
    PLATFORM="linux/arm64"
    ````

3. Then build and push the container images using the provided Dockerfiles:

  - `ns-consumer`:

    ```shell
    # build
    docker buildx build -t ghcr. io/dataoneorg/notification-consumer:"$TAG" \
        -f docker/Dockerfile-consumer --build-arg TAG=$TAG --build-arg NS_VERSION=${NS_VERSION} \
        --platform "$PLATFORM" --no-cache .

    # push
    docker push ghcr.io/dataoneorg/notification-consumer:"$TAG"
    ```

  - `ns-web-api`:

    ```shell
    # build
    docker buildx build -t ghcr. io/dataoneorg/notification-service:"$TAG" \
        -f docker/Dockerfile-web-api --build-arg TAG=$TAG --build-arg NS_VERSION=${NS_VERSION} \
        --platform "$PLATFORM" --no-cache .

    # push
     docker push ghcr.io/dataoneorg/notification-service:"$TAG"
    ```

  - `ns-source`:

    ```shell
    docker buildx build -t ghcr.io/dataoneorg/notification-source:"$TAG" \
        -f docker/Dockerfile-source --build-arg TAG="$TAG" --build-arg NS_VERSION="$NS_VERSION" \
        --platform "$PLATFORM" .
    docker push ghcr.io/dataoneorg/notification-source:"$TAG"
    ```

## Appendix 2: Building and Running on a Localhost Web Application Server

> [!NOTE]
> **Prerequisites:**
> In addition to the Java and maven versions listed above, you will need:
> 1. [Apache TomEE](https://tomee.apache.org) MicroProfile v10+ (or another web application server that is fully compliant with [Jakarta EE](#jakarta-ee) 10.
>
>   >*Tomcat version 10 is NOT yet fully compliant with Jakarta EE 10, so for the time being, it is recommended to use **Apache TomEE**, which is an Apache-maintained combination of Tomcat and the additional libraries needed to support Jakarta EE. TomEE is available in different "flavors"; choose the `MicroProfile` version.)*
> 2. A running PostgreSQL database. This can easily be started in a container, using the provided script: `./scripts/docker-run-db.sh`.
> 3. RabbitMQ: you should be able to configure Notification Service to work with any RabbitMQ instance, by editing the settings in `ns-common/src/main/resources/properties.yaml`. This approach is not tested or supported, but should work if you have a working RabbitMQ instance running on your local machine.

1. Build with maven (`mvn clean package -DskipTests`)
2. **ns-web-api:** Copy the war file to your TomEE webapps directory:

    ```shell
    $ cp ./ns-web-api/target/ns-web-api-[VERSION].war $TOMEE_HOME/webapps/notifications.war
      # The final war file name determines the context used in the URL.
      # In this case, the context is `notifications` (from `notifications.war`),
      # so the base URL will be `http://localhost:8080/notifications/...etc`.
    ```
...and (re)start TomEE. You can then visit the URL: http://localhost:8080/notifications/v1/metrics/ping, which should return `{"status":"ok"}`. You can also validate that the service is working correctly by running the [smoke tests](#smoke-tests).

3. **ns-consumer:** run the jar file from the command line:

    ```shell
    $ java -jar ./ns-consumer/target/ns-consumer-[VERSION].jar
    ```

4. **ns-source:** This is run by a cron job in k8s, but can be run locally using:

    ```shell
    $ java -jar ./ns-source/target/ns-source-[VERSION].jar
    ```

   You can add new sources under `nssource.eventSources`, each with a `className`
   and any source-specific settings. Source classes must implement the `EventSource` interface, have
   a public no-argument constructor, and leave the shared `SubscriptionProcessor` open
   for the runner to close.


## License
```
Copyright [2024] [Regents of the University of California]

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

## Acknowledgements
Work on this package was supported by:

- DataONE Network
- Arctic Data Center: NSF-PLR grant #2042102 to M. B. Jones, A. Budden, M. Schildhauer, and
  J. Dozier

Additional support was provided for collaboration by the National Center for Ecological Analysis and
Synthesis, a Center funded by the University of California, Santa Barbara, and the State of
California.

<a href="https://dataone.org">
<img src="https://user-images.githubusercontent.com/6643222/162324180-b5cf0f5f-ae7a-4ca6-87c3-9733a2590634.png"
  alt="DataONE_footer" style="width:44%;padding-right:5%;">
</a>
<a href="https://www.nceas.ucsb.edu">
<img src="https://www.nceas.ucsb.edu/sites/default/files/2020-03/NCEAS-full%20logo-4C.png"
  alt="NCEAS_footer" style="width:44%;padding-top:3%;padding-bottom:3%; background-color: white;">
</a>
