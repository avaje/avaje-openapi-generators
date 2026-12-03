package io.avaje.openapi.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.core.util.Yaml;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.tags.Tag;
import io.swagger.v3.parser.OpenAPIV3Parser;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

/** Combine OpenAPI documents that use relative server URL prefixes. */
@Mojo(name = "combine", defaultPhase = LifecyclePhase.PROCESS_RESOURCES, threadSafe = true)
public final class CombineMojo extends AbstractMojo {

  /** OpenAPI YAML or JSON files to combine. */
  @Parameter(required = true)
  private List<File> inputSpecs;

  /** Output OpenAPI YAML or JSON file. The extension selects the output format. */
  @Parameter(required = true)
  private File outputFile;

  /** Title for the combined document; defaults to the first input document's title. */
  @Parameter
  private String title;

  /** Version for the combined document; defaults to the first input document's version. */
  @Parameter
  private String version;

  /** Description for the combined document; defaults to the first input document's description. */
  @Parameter
  private String description;

  @Override
  public void execute() throws MojoExecutionException {
    if (inputSpecs == null || inputSpecs.isEmpty()) {
      throw new MojoExecutionException("At least one inputSpec is required");
    }
    if (outputFile == null) {
      throw new MojoExecutionException("outputFile is required");
    }

    var documents = new ArrayList<SourceDocument>();
    for (var input : inputSpecs) {
      if (input == null || !input.isFile()) {
        throw new MojoExecutionException("inputSpec does not exist or is not a file: " + input);
      }
      var result = new OpenAPIV3Parser().readLocation(input.getAbsolutePath(), null, null);
      if (result == null || result.getOpenAPI() == null) {
        throw new MojoExecutionException("Unable to parse OpenAPI spec " + input);
      }
      if (result.getMessages() != null) {
        result.getMessages().forEach(message -> getLog().warn(input + ": " + message));
      }
      // external refs are not resolved: swagger-parser's resolver inlines referenced
      // parameters and injects defaults, which would change the contract's shape
      requireLocalReferences(Json.mapper().valueToTree(result.getOpenAPI()), input);
      documents.add(new SourceDocument(input, result.getOpenAPI()));
    }

    var combined = combine(documents);
    combined.getInfo()
      .title(title == null ? combined.getInfo().getTitle() : title)
      .version(version == null ? combined.getInfo().getVersion() : version)
      .description(description == null ? combined.getInfo().getDescription() : description);

    var outputPath = outputFile.toPath();
    try {
      var parent = outputPath.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(outputPath, serialize(combined, outputFile));
    } catch (IOException e) {
      throw new MojoExecutionException("Failed to write combined OpenAPI spec to " + outputFile, e);
    }
    getLog().info("Combined " + documents.size() + " OpenAPI specs into " + outputFile);
  }

  private static OpenAPI combine(List<SourceDocument> documents) throws MojoExecutionException {
    var first = documents.get(0).openAPI();
    var info = first.getInfo();
    if (info == null) {
      throw new MojoExecutionException("OpenAPI spec has no info object: " + documents.get(0).file());
    }
    if (first.getOpenapi() == null || !first.getOpenapi().startsWith("3.0.")) {
      throw new MojoExecutionException("Only OpenAPI 3.0 specs are supported");
    }

    var combined = new OpenAPI()
      .openapi(first.getOpenapi())
      .info(new Info()
        .title(info.getTitle())
        .version(info.getVersion())
        .description(info.getDescription())
        .termsOfService(info.getTermsOfService())
        .contact(info.getContact())
        .license(info.getLicense()))
      .servers(List.of(new Server().url("/")))
      .paths(new Paths())
      .components(emptyComponents());

    var tagsByName = new LinkedHashMap<String, Tag>();
    for (var document : documents) {
      var source = namespaceConflicts(document.openAPI(), combined.getComponents(), document.file());
      if (!first.getOpenapi().equals(source.getOpenapi())) {
        throw new MojoExecutionException("OpenAPI version differs in " + document.file());
      }
      mergePaths(combined.getPaths(), source, document.file());
      mergeComponents(combined.getComponents(), source.getComponents(), document.file());
      mergeTags(tagsByName, source.getTags(), document.file());
      applyRootSecurity(source);
    }
    if (!tagsByName.isEmpty()) {
      combined.setTags(new ArrayList<>(tagsByName.values()));
    }
    return combined;
  }

  private static final List<String> COMPONENT_TYPES = List.of(
    "schemas", "responses", "parameters", "examples", "requestBodies",
    "headers", "securitySchemes", "links", "callbacks");

  /**
   * Rename source components that conflict with already-merged target components and
   * rewrite references to them. Renaming a component changes the definitions that
   * reference it, which can create further conflicts, so this iterates to a fixpoint.
   */
  private static OpenAPI namespaceConflicts(OpenAPI source, Components target, File sourceFile)
    throws MojoExecutionException {
    if (source.getComponents() == null) {
      return source;
    }
    var original = (ObjectNode) Json.mapper().valueToTree(source);
    var originalComponents = original.get("components");
    if (originalComponents == null || !originalComponents.isObject()) {
      return source;
    }
    var targetComponents = (ObjectNode) Json.mapper().valueToTree(target);

    var renamed = new LinkedHashMap<String, Map<String, String>>();
    var rewritten = original;
    var changed = true;
    while (changed) {
      changed = false;
      var rewrittenComponents = rewritten.get("components");
      for (var type : COMPONENT_TYPES) {
        var originalMap = originalComponents.get(type);
        var targetMap = targetComponents.get(type);
        if (originalMap == null || targetMap == null) {
          continue;
        }
        var typeRenames = renamed.computeIfAbsent(type, key -> new LinkedHashMap<>());
        var names = originalMap.fieldNames();
        while (names.hasNext()) {
          var name = names.next();
          if (typeRenames.containsKey(name)) {
            continue;
          }
          var existing = targetMap.get(name);
          var current = rewrittenComponents.path(type).get(name);
          if (existing != null && !existing.equals(current)) {
            typeRenames.put(name, uniqueComponentName(sourceFile, name, targetMap, originalMap, current));
            changed = true;
          }
        }
      }
      if (changed) {
        rewritten = original.deepCopy();
        applyRenames(rewritten, renamed);
      }
    }
    renamed.values().removeIf(Map::isEmpty);
    if (renamed.isEmpty()) {
      return source;
    }
    try {
      return Json.mapper().treeToValue(rewritten, OpenAPI.class);
    } catch (IOException e) {
      throw new MojoExecutionException("Failed to namespace OpenAPI components in " + sourceFile, e);
    }
  }

  private static void applyRenames(ObjectNode root, Map<String, Map<String, String>> renamed) {
    var components = (ObjectNode) root.get("components");
    for (var typeNames : renamed.entrySet()) {
      var componentMap = (ObjectNode) components.get(typeNames.getKey());
      for (var name : typeNames.getValue().entrySet()) {
        JsonNode definition = componentMap.remove(name.getKey());
        componentMap.set(name.getValue(), definition);
      }
    }
    rewriteReferences(root, renamed);
  }

  private static String uniqueComponentName(
    File sourceFile, String name, JsonNode target, JsonNode source, JsonNode definition) {
    var base = sourceFile.getName().replaceFirst("\\.(yaml|yml|json)$", "")
      .replaceAll("[^A-Za-z0-9_]", "_");
    if (base.isEmpty() || Character.isDigit(base.charAt(0))) {
      base = "_" + base;
    }
    var candidate = base + "_" + name;
    var suffix = 2;
    while ((target.has(candidate) && !target.get(candidate).equals(definition)) || source.has(candidate)) {
      candidate = base + "_" + name + "_" + suffix++;
    }
    return candidate;
  }

  private static boolean sameDefinition(Object left, Object right) {
    return Json.mapper().valueToTree(left).equals(Json.mapper().valueToTree(right));
  }

  private static void requireLocalReferences(JsonNode node, File sourceFile) throws MojoExecutionException {
    if (node.isObject()) {
      var reference = node.get("$ref");
      if (reference != null && reference.isTextual() && !reference.textValue().startsWith("#/")) {
        throw new MojoExecutionException(
          "Unresolved external $ref in " + sourceFile + ": " + reference.textValue());
      }
    }
    if (node.isContainerNode()) {
      for (var child : node) {
        requireLocalReferences(child, sourceFile);
      }
    }
  }

  private static void rewriteReferences(JsonNode node, Map<String, Map<String, String>> renamed) {
    if (node.isObject()) {
      var object = (ObjectNode) node;
      rewriteSecurityRequirements(object.get("security"), renamed.get("securitySchemes"));
      var reference = object.get("$ref");
      if (reference != null && reference.isTextual()) {
        var value = reference.textValue();
        for (var typeNames : renamed.entrySet()) {
          for (var name : typeNames.getValue().entrySet()) {
            var oldRef = "#/components/" + typeNames.getKey() + "/" + escapePointer(name.getKey());
            if (value.equals(oldRef) || value.startsWith(oldRef + "/")) {
              object.put("$ref", "#/components/" + typeNames.getKey() + "/"
                + escapePointer(name.getValue()) + value.substring(oldRef.length()));
              value = object.get("$ref").textValue();
              break;
            }
          }
        }
      }
      object.elements().forEachRemaining(child -> rewriteReferences(child, renamed));
    } else if (node.isArray()) {
      node.elements().forEachRemaining(child -> rewriteReferences(child, renamed));
    }
  }

  private static void rewriteSecurityRequirements(JsonNode node, Map<String, String> renamed) {
    if (renamed == null || node == null || !node.isArray()) {
      return;
    }
    node.elements().forEachRemaining(requirement -> {
      if (requirement instanceof ObjectNode) {
        var object = (ObjectNode) requirement;
        for (var name : renamed.entrySet()) {
          JsonNode value = object.remove(name.getKey());
          if (value != null) {
            object.set(name.getValue(), value);
          }
        }
      }
    });
  }

  private static String escapePointer(String name) {
    return name.replace("~", "~0").replace("/", "~1");
  }

  private static Components emptyComponents() {
    return new Components()
      .schemas(new LinkedHashMap<>())
      .responses(new LinkedHashMap<>())
      .parameters(new LinkedHashMap<>())
      .examples(new LinkedHashMap<>())
      .requestBodies(new LinkedHashMap<>())
      .headers(new LinkedHashMap<>())
      .securitySchemes(new LinkedHashMap<>())
      .links(new LinkedHashMap<>())
      .callbacks(new LinkedHashMap<>());
  }

  private static void mergePaths(Paths target, OpenAPI source, File sourceFile)
    throws MojoExecutionException {
    var prefix = serverPrefix(source, sourceFile);
    if (source.getPaths() == null) {
      return;
    }
    for (var path : source.getPaths().entrySet()) {
      var pathItem = path.getValue();
      if (pathItem.getServers() != null && !pathItem.getServers().isEmpty()) {
        throw new MojoExecutionException(
          "Path-level servers are not supported when combining " + sourceFile + ": " + path.getKey());
      }
      var fullPath = prefix + (path.getKey().startsWith("/") ? path.getKey() : "/" + path.getKey());
      if (target.putIfAbsent(fullPath, pathItem) != null) {
        throw new MojoExecutionException("Duplicate combined path " + fullPath + " from " + sourceFile);
      }
    }
  }

  private static String serverPrefix(OpenAPI source, File sourceFile) throws MojoExecutionException {
    if (source.getServers() == null || source.getServers().isEmpty()) {
      return "";
    }
    if (source.getServers().size() != 1) {
      throw new MojoExecutionException("Expected one server URL in " + sourceFile);
    }
    var url = source.getServers().get(0).getUrl();
    if (url == null || url.isBlank()) {
      throw new MojoExecutionException("Server URL is empty in " + sourceFile);
    }
    if (url.contains("://") || url.startsWith("//") || url.contains("?") || url.contains("#")) {
      throw new MojoExecutionException("Only relative server URL prefixes are supported in " + sourceFile + ": " + url);
    }
    var prefix = url.startsWith("/") ? url : "/" + url;
    while (prefix.endsWith("/") && prefix.length() > 1) {
      prefix = prefix.substring(0, prefix.length() - 1);
    }
    return prefix.equals("/") ? "" : prefix;
  }

  private static void mergeComponents(Components target, Components source, File sourceFile)
    throws MojoExecutionException {
    if (source == null) {
      return;
    }
    mergeComponentMap("schemas", target.getSchemas(), source.getSchemas(), sourceFile);
    mergeComponentMap("responses", target.getResponses(), source.getResponses(), sourceFile);
    mergeComponentMap("parameters", target.getParameters(), source.getParameters(), sourceFile);
    mergeComponentMap("examples", target.getExamples(), source.getExamples(), sourceFile);
    mergeComponentMap("requestBodies", target.getRequestBodies(), source.getRequestBodies(), sourceFile);
    mergeComponentMap("headers", target.getHeaders(), source.getHeaders(), sourceFile);
    mergeComponentMap("securitySchemes", target.getSecuritySchemes(), source.getSecuritySchemes(), sourceFile);
    mergeComponentMap("links", target.getLinks(), source.getLinks(), sourceFile);
    mergeComponentMap("callbacks", target.getCallbacks(), source.getCallbacks(), sourceFile);
  }

  private static <T> void mergeComponentMap(
    String componentType, Map<String, T> target, Map<String, T> source, File sourceFile)
    throws MojoExecutionException {
    if (source == null) {
      return;
    }
    for (var entry : source.entrySet()) {
      var existing = target.putIfAbsent(entry.getKey(), entry.getValue());
      if (existing != null && !sameDefinition(existing, entry.getValue())) {
        throw new MojoExecutionException(
          "Conflicting OpenAPI component " + componentType + "/" + entry.getKey() + " in " + sourceFile);
      }
    }
  }

  private static void mergeTags(Map<String, Tag> target, List<Tag> source, File sourceFile)
    throws MojoExecutionException {
    if (source == null) {
      return;
    }
    for (var tag : source) {
      var existing = target.putIfAbsent(tag.getName(), tag);
      if (existing != null && !sameDefinition(existing, tag)) {
        throw new MojoExecutionException("Conflicting OpenAPI tag " + tag.getName() + " in " + sourceFile);
      }
    }
  }

  private static void applyRootSecurity(OpenAPI source) {
    if (source.getSecurity() == null || source.getSecurity().isEmpty() || source.getPaths() == null) {
      return;
    }
    source.getPaths().values().stream()
      .flatMap(pathItem -> pathItem.readOperations().stream())
      .filter(operation -> operation.getSecurity() == null)
      .forEach(operation -> operation.setSecurity(source.getSecurity()));
  }

  private static String serialize(OpenAPI openAPI, File outputFile) throws MojoExecutionException {
    var name = outputFile.getName().toLowerCase();
    if (name.endsWith(".yaml") || name.endsWith(".yml")) {
      return Yaml.pretty(openAPI);
    }
    if (name.endsWith(".json")) {
      return Json.pretty(openAPI);
    }
    throw new MojoExecutionException("outputFile must have a .yaml, .yml, or .json extension: " + outputFile);
  }

  private static final class SourceDocument {

    private final File file;
    private final OpenAPI openAPI;

    private SourceDocument(File file, OpenAPI openAPI) {
      this.file = file;
      this.openAPI = openAPI;
    }

    private File file() {
      return file;
    }

    private OpenAPI openAPI() {
      return openAPI;
    }
  }
}
