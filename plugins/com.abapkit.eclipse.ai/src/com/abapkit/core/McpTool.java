package com.abapkit.core;

import java.util.Map;

/**
 * Metadata and JSON Schema for an MCP tool exposed by the local AbapKit MCP server.
 */
public record McpTool(
        String name,
        String description,
        Map<String, Object> inputSchema
) {}
