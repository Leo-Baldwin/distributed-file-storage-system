package com.leo.dfss.protocol;

/**
 * Protocol message used to register a new node.
 */
public class NodeRegisterRequest {

    private String type = "NODE_REGISTER";
    private String nodeId;
    private String host;
    private int port;
    private long capacityBytes;
    private String failureDomain;
    private long freeBytes = -1; // -1 = unknown
    private java.util.List<String> catalogPointers; // catalog backup pointers this node holds (JSON), newest first
    private int bodyLength = 0;

    public NodeRegisterRequest() {}

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getNodeId() {
        return nodeId;
    }

    public void setNodeId(String nodeId) {
        this.nodeId = nodeId;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public long getCapacityBytes() {
        return capacityBytes;
    }

    public void setCapacityBytes(long capacityBytes) {
        this.capacityBytes = capacityBytes;
    }

    public String getFailureDomain() {
        return failureDomain;
    }

    public void setFailureDomain(String failureDomain) {
        this.failureDomain = failureDomain;
    }

    public int getBodyLength() {
        return bodyLength;
    }

    public void setBodyLength(int bodyLength) {
        this.bodyLength = bodyLength;
    }

    public long getFreeBytes() {
        return freeBytes;
    }

    public void setFreeBytes(long freeBytes) {
        this.freeBytes = freeBytes;
    }

    public java.util.List<String> getCatalogPointers() {
        return catalogPointers;
    }

    public void setCatalogPointers(java.util.List<String> catalogPointers) {
        this.catalogPointers = catalogPointers;
    }
}
