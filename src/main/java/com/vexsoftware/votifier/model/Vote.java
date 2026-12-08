package com.vexsoftware.votifier.model;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * NuVotifier-compatible vote model, provided by ZenVotifier so existing
 * NuVotifier listener plugins work unchanged against its events.
 * API-compatible reimplementation of NuVotifier's model class.
 */
public class Vote {

    private String serviceName;
    private String username;
    private String address;
    private String timeStamp;
    private byte[] additionalData;

    @Deprecated
    public Vote() {
    }

    public Vote(String serviceName, String username, String address, String timeStamp) {
        this.serviceName = serviceName;
        this.username = username;
        this.address = address;
        this.timeStamp = timeStamp;
        this.additionalData = null;
    }

    public Vote(String serviceName, String username, String address, String timeStamp, byte[] additionalData) {
        this.serviceName = serviceName;
        this.username = username;
        this.address = address;
        this.timeStamp = timeStamp;
        this.additionalData = additionalData == null ? null : additionalData.clone();
    }

    public Vote(Vote vote) {
        this(vote.getServiceName(), vote.getUsername(), vote.getAddress(), vote.getTimeStamp(),
                vote.getAdditionalData() == null ? null : vote.getAdditionalData().clone());
    }

    private static String getTimestamp(JsonElement object) {
        try {
            return Long.toString(object.getAsLong());
        } catch (Exception e) {
            return object.getAsString();
        }
    }

    public Vote(JsonObject jsonObject) {
        this(jsonObject.get("serviceName").getAsString(),
                jsonObject.get("username").getAsString(),
                jsonObject.get("address").getAsString(),
                getTimestamp(jsonObject.get("timestamp")));
        if (jsonObject.has("additionalData")) {
            additionalData = Base64.getDecoder().decode(jsonObject.get("additionalData").getAsString());
        }
    }

    @Override
    public String toString() {
        String data;
        if (additionalData == null) {
            data = "null";
        } else {
            data = Base64.getEncoder().encodeToString(additionalData);
        }

        return "Vote (from:" + serviceName + " username:" + username
                + " address:" + address + " timeStamp:" + timeStamp
                + " additionalData:" + data + ")";
    }

    @Deprecated
    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public String getServiceName() {
        return serviceName;
    }

    @Deprecated
    public void setUsername(String username) {
        this.username = username;
    }

    public String getUsername() {
        return username;
    }

    @Deprecated
    public void setAddress(String address) {
        this.address = address;
    }

    public String getAddress() {
        return address;
    }

    @Deprecated
    public void setTimeStamp(String timeStamp) {
        this.timeStamp = timeStamp;
    }

    public String getTimeStamp() {
        return timeStamp;
    }

    public byte[] getAdditionalData() {
        return additionalData == null ? null : additionalData.clone();
    }

    public JsonObject serialize() {
        JsonObject ret = new JsonObject();
        ret.addProperty("serviceName", serviceName);
        ret.addProperty("username", username);
        ret.addProperty("address", address);
        ret.addProperty("timestamp", timeStamp);
        if (additionalData != null) {
            ret.addProperty("additionalData", Base64.getEncoder().encodeToString(additionalData));
        }
        return ret;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Vote vote)) {
            return false;
        }
        return Objects.equals(serviceName, vote.serviceName)
                && Objects.equals(username, vote.username)
                && Objects.equals(address, vote.address)
                && Objects.equals(timeStamp, vote.timeStamp)
                && Arrays.equals(additionalData, vote.additionalData);
    }

    @Override
    public int hashCode() {
        int result = Objects.hashCode(serviceName);
        result = 31 * result + Objects.hashCode(username);
        result = 31 * result + Objects.hashCode(address);
        result = 31 * result + Objects.hashCode(timeStamp);
        return result;
    }
}
