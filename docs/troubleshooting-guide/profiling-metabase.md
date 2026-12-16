---
title: Profiling your Metabase
summary: Use JMX and VisualVM to diagnose memory problems, stalls, and slow response times in your Metabase.
redirect_from:
  - /docs/latest/operations-guide/jmx-monitoring
  - /docs/latest/operations-guide/enable-jmx
  - /docs/latest/installation-and-operation/monitoring-metabase
---

# Profiling your Metabase

Diagnosing performance-related issues can be a challenge. Luckily, the JVM ships with tools that can help diagnose many common issues. Enabling JMX and using a tool like VisualVM can help diagnose issues related to running out of memory, a stalled Metabase, or slow response times.

This guide assumes that you have the VisualVM tool installed locally. VisualVM is included with OpenJDK and the Oracle JDK. You can find VisualJVM in the `bin` directory of the JDK installation. Some Linux distributions separate VisualVM from the JDK, in which case it's a separate `visualvm` package.

## Connecting to a local Metabase

If you have VisualVM installed on your Metabase server and are able to run VisualVM there, this is the easiest path as there is no need to set up remote communication with your metabase instance. In this scenario, start Metabase like you would normally and separately start VisualVM.

![localprocess](https://cdn.metabase.com/docs/c475359d30ddde6eaa6c795f05efe32871e42b3a16da3b3adf38e8c62d3a7b99/LocalProcessVisualVM.png?w=1099&h=859)

## Connecting to a remote Metabase

Monitoring a remote Metabase instance (or a local instance running in a docker container) is probably more common, but requires more setup. First we need to specify some system properties that let the JVM know that we want to allow remote monitoring. Assuming we are running Metabase using `java -jar metabase.jar`, we'd need to change the invocation to the below command, which includes the properties:

```sh
java --add-to-start=jmx,jmx-remote \
     -Dcom.sun.management.jmxremote \
     -Dcom.sun.management.jmxremote.port=1099 \
     -Dcom.sun.management.jmxremote.rmi.port=1099 \
     -Dcom.sun.management.jmxremote.authenticate=false \
     -Dcom.sun.management.jmxremote.ssl=false \
     -Dcom.sun.management.jmxremote.local.only=false \
     -Djava.rmi.server.hostname=<Metabase Hostname> \
     -jar metabase.jar
```

Port `1099` is a typical RMI/JMX port, but it can be any accessible port.

The above command opens up your application to monitoring by anyone and should only be used when on a trusted network for a short period of time. Securing this connection is possible, see [the Oracle
docs](https://docs.oracle.com/javase/8/docs/technotes/guides/management/agent.html).

If you're running Metabase in a `docker` container, you'll need to specify the system properties detailed above and will also need to ensure the port is open. Docker allows specifying environment variables via a separate file that can be passed into the `docker run` invocation. You can create a file called `metabase-vars.env` with `JAVA_OPTS` specified:

```
JAVA_OPTS=-Dcom.sun.management.jmxremote.port=1099 -Dcom.sun.management.jmxremote.rmi.port=1099 -Dcom.sun.management.jmxremote.authenticate=false -Dcom.sun.management.jmxremote.ssl=false -Dcom.sun.management.jmxremote.local.only=false -Djava.rmi.server.hostname=<Metabase Hostname>
```

This file expects to have each environment variable on its own line with no line breaks:

```sh
docker run --env-file=metabase-vars.env -d -p 3000:3000 -p 1099:1099 -h <Metabase Hostname> --name metabase metabase/metabase
```

The addition `-p 1099:1099` opens the JMX port for monitoring and the `--env-file=metabase-vars.env` passes in the extra JMX related environment variables. With the instance started, VisualVM needs to know how to connect to the running instance. First add a new remote instance:

![addremotehost](https://cdn.metabase.com/docs/56674d4e9855350194083394e987a1835aaabfea6d9214a9ea33736d09570eca/AddRemoteHost.png?w=1276&h=378)

Then use the hostname you specified above:

![sethostname](https://cdn.metabase.com/docs/d72bf9e41883de3081e0fa5fdefe622328f798b81ac3a06d505a0e736bd23890/SetRemoteHostName.png?w=376&h=142)

Your local machine must be able to refer to the hostname you specified (which might require a hosts entry):

![addjmxhost](https://cdn.metabase.com/docs/85dd9739eec5ce6fcdf4100899f8499ca318def1661b51712bebd925ec7270a0/ClickAddJMXHost.png?w=1280&h=1403)

If you're using Docker, the port specified for the JMX host needs to match the system property and the exposed port:

![jmxport](https://cdn.metabase.com/docs/4af25a507ce11416c6e8e0b4297ce4d95f00824cdb53afb872d9472ca28bd785/EnterJMXPort.png?w=441&h=308)

Next open the new remote JMX process:

![jmxinstance](https://cdn.metabase.com/docs/a5cd2a6973b0ef1f84bb26d42b8448ee2fee82e20726d302239fad46ea9aea15/OpenRemoteInstance.png?w=1277&h=576)

## Runtime information

Connecting to a running Metabase with VisualVM makes a lot of runtime information available. Here are some highlights:

### Heap dump

When running into memory-related issues, typically the first question to ask is: what is consuming extra memory? A heap dump will take a snapshot of everything in memory at that specific point of time. That memory snapshot can be analyzed later by tools like the [Eclipse Memory Analyzer Tool](https://eclipse.dev/mat/). Create a heap dump from the "Monitor" tab:

![heapdump](https://cdn.metabase.com/docs/f464f92c33983ed872e36a692a038ef1f49e599892c211aa47f9d9b02560f85a/HeapDump.png?w=1274&h=815)

### Thread dump

Another useful picture of a running Metabase system is a Thread Dump. In cases when Metabase appears stalled or slow, a thread dump will indicate what each thread is executing (or blocked on) for that specific point in time. Collect a thread dump via the "Threads" tab:

![threaddump](https://cdn.metabase.com/docs/f783eda6714125745063fcf9b090c51a32f3198ec9cc07f7c0df7949a4b7788f/ThreadDump.png?w=1278&h=579)

## Further reading

- [Running Metabase](./running.md)
- [Observability with Prometheus](../installation-and-operation/observability-with-prometheus.md)
