package com.github.vanes430.zenvotifier;

import org.jetbrains.annotations.NotNull;

public class Vote {

    private final String serviceName;
    private final String username;
    private final String address;
    private final String timeStamp;
    private final String sourceAddress;

    public Vote(String serviceName, String username, String address, String timeStamp, String sourceAddress) {
        this.serviceName = serviceName;
        this.username = username;
        this.address = address;
        this.timeStamp = timeStamp;
        this.sourceAddress = sourceAddress;
    }

    public String getServiceName() {
        return serviceName;
    }

    public String getUsername() {
        return username;
    }

    public String getAddress() {
        return address;
    }

    public String getTimeStamp() {
        return timeStamp;
    }

    public String getSourceAddress() {
        return sourceAddress;
    }

    @Override
    public @NotNull String toString() {
        return "Vote{serviceName='" + serviceName + "', username='" + username + "', address='" + address
                + "', timeStamp='" + timeStamp + "', sourceAddress='" + sourceAddress + "'}";
    }
}
