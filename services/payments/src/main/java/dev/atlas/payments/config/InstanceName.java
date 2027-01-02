package dev.atlas.payments.config;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** This instance, for the names of its leader sessions: the host's name, which is the container's or the pod's. */
final class InstanceName {

    private InstanceName() {}

    static String get() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }
}
