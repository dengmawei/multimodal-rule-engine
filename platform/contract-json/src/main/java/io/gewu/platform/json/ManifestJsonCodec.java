package io.gewu.platform.json;

import io.gewu.platform.contracts.Manifest;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Descriptor parser only: does not inspect archives, load Java, authorize capabilities or install
 * packages.
 */
public final class ManifestJsonCodec {
  public Manifest read(String json) {
    JsonNode n = JsonSupport.parse(json);
    Set<String> required =
        Set.of(
            "packageFormatVersion",
            "packageId",
            "packageVersion",
            "operatorType",
            "definition",
            "configSchema",
            "compatibility",
            "requiredCapabilities",
            "providedCapabilities",
            "backend",
            "frontend");
    Set<String> allowed = new HashSet<>(required);
    allowed.addAll(
        Set.of("optionalCapabilities", "displayName", "description", "category", "annotations"));
    JsonSupport.fields(n, "", allowed, required);
    for (String key : n.propertyNames())
      if (n.get(key).isNull())
        throw new WireException(JsonSupport.child("", key), "manifest field cannot be null");
    JsonSupport.fields(
        n.get("compatibility"),
        "/compatibility",
        Set.of("backendSdkMajor", "frontendBridgeMajor", "javaRelease", "contractProfile"),
        Set.of("backendSdkMajor", "frontendBridgeMajor", "javaRelease", "contractProfile"));
    JsonSupport.fields(
        n.get("backend"),
        "/backend",
        Set.of("mode", "entryJar", "dependencyDirectory", "plannerClass", "factoryClass",
            "codecs", "asyncOperations"),
        Set.of("mode", "entryJar", "plannerClass", "factoryClass"));
    JsonSupport.fields(
        n.get("frontend"),
        "/frontend",
        Set.of("mode", "entry", "previewContextProfile", "requestedCapabilities"),
        Set.of("mode", "entry", "requestedCapabilities"));
    for (String section : List.of("backend", "frontend"))
      for (var e : n.get(section).properties())
        if (e.getValue().isNull())
          throw new WireException(
              "/" + section + "/" + e.getKey(), "manifest field cannot be null");
    ObjectNode root = (ObjectNode) n;
    if (!root.has("optionalCapabilities")) root.putObject("optionalCapabilities");
    if (!root.has("annotations")) root.putObject("annotations");
    if (!root.has("category")) root.putArray("category");
    return (Manifest) RecordWire.read(root, Manifest.class, "");
  }

  public String write(Manifest manifest) {
    return JsonSupport.write(RecordWire.write(Objects.requireNonNull(manifest)));
  }
}
