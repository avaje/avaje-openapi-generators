package io.avaje.openapi.maven;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.swagger.v3.parser.OpenAPIV3Parser;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.maven.plugin.MojoExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CombineMojoTest {

  @TempDir
  Path tempDir;

  @Test
  void combinesPathsWithServerPrefixesAndSharedComponents() throws Exception {
    var first = writeSpec("central.yaml", "/api/central/v1", "/machines/search");
    var second = writeSpec("consolidation.yaml", "/api/consolidation/v1", "/machines/search");
    var output = tempDir.resolve("combined.yaml");
    var mojo = mojo(List.of(first.toFile(), second.toFile()), output);

    mojo.execute();

    var combined = new OpenAPIV3Parser().read(output.toString());
    assertThat(combined.getServers()).singleElement()
      .satisfies(server -> assertThat(server.getUrl()).isEqualTo("/"));
    assertThat(combined.getPaths().keySet())
      .containsExactlyInAnyOrder(
        "/api/central/v1/machines/search",
        "/api/consolidation/v1/machines/search");
    assertThat(combined.getComponents().getSchemas()).containsKey("Machine");
    assertThat(combined.getPaths().get("/api/central/v1/machines/search")
      .getGet().getResponses().get("200").getContent().get("application/json")
      .getSchema().get$ref()).isEqualTo("#/components/schemas/Machine");
  }

  @Test
  void namespacesConflictingComponentsAndUpdatesReferences() throws Exception {
    var first = writeSpec("first.yaml", "/api/first", "/items");
    var second = tempDir.resolve("asset-management-v1.yaml");
    Files.writeString(second, spec("/api/second", "/items", "integer"));
    var mojo = mojo(List.of(first.toFile(), second.toFile()), tempDir.resolve("combined.yaml"));

    mojo.execute();

    var combined = new OpenAPIV3Parser().read(tempDir.resolve("combined.yaml").toString());
    assertThat(combined.getComponents().getSchemas())
      .containsKeys("Machine", "asset_management_v1_Machine");
    assertThat(combined.getPaths().get("/api/second/items")
      .getGet().getResponses().get("200").getContent().get("application/json")
      .getSchema().get$ref()).isEqualTo("#/components/schemas/asset_management_v1_Machine");
  }

  @Test
  void updatesSecurityRequirementsWhenSecuritySchemesAreNamespaced() throws Exception {
    var first = writeSecuritySpec("first.yaml", "/api/first", "X-First");
    var second = writeSecuritySpec("asset-management-v1.yaml", "/api/second", "X-Second");
    var output = tempDir.resolve("combined.yaml");
    var mojo = mojo(List.of(first.toFile(), second.toFile()), output);

    mojo.execute();

    var combined = new OpenAPIV3Parser().read(output.toString());
    assertThat(combined.getComponents().getSecuritySchemes())
      .containsKeys("apiKey", "asset_management_v1_apiKey");
    assertThat(combined.getPaths().get("/api/second/items").getGet().getSecurity())
      .singleElement()
      .satisfies(requirement -> assertThat(requirement).containsKey("asset_management_v1_apiKey"));
  }

  @Test
  void namespacesComponentsThatConflictOnlyThroughRenamedReferences() throws Exception {
    var first = tempDir.resolve("first.yaml");
    Files.writeString(first, pageSpec("/api/first", "string"));
    var second = tempDir.resolve("second.yaml");
    Files.writeString(second, pageSpec("/api/second", "integer"));
    var output = tempDir.resolve("combined.yaml");
    var mojo = mojo(List.of(first.toFile(), second.toFile()), output);

    mojo.execute();

    var combined = new OpenAPIV3Parser().read(output.toString());
    assertThat(combined.getComponents().getSchemas())
      .containsOnlyKeys("Page", "Item", "second_Page", "second_Item");
    var itemProperty = (io.swagger.v3.oas.models.media.Schema<?>) combined.getComponents().getSchemas()
      .get("second_Page").getProperties().get("item");
    assertThat(itemProperty.get$ref()).isEqualTo("#/components/schemas/second_Item");
    assertThat(combined.getPaths().get("/api/second/items")
      .getGet().getResponses().get("200").getContent().get("application/json")
      .getSchema().get$ref()).isEqualTo("#/components/schemas/second_Page");
  }

  @Test
  void failsOnExternalReferences() throws Exception {
    Files.writeString(tempDir.resolve("common.yaml"), String.join("\n",
      "components:",
      "  schemas:",
      "    Machine:",
      "      type: string",
      ""));
    var first = tempDir.resolve("first.yaml");
    Files.writeString(first, spec("/api/first", "/items", "string")
      .replace("'#/components/schemas/Machine'", "'./common.yaml#/components/schemas/Machine'"));
    var mojo = mojo(List.of(first.toFile()), tempDir.resolve("combined.yaml"));

    assertThatThrownBy(mojo::execute)
      .isInstanceOf(MojoExecutionException.class)
      .hasMessageContaining("Unresolved external $ref")
      .hasMessageContaining("./common.yaml#/components/schemas/Machine");
  }

  @Test
  void failsOnDuplicateCombinedPath() throws Exception {
    var first = writeSpec("first.yaml", "/api/v1", "/items");
    var second = writeSpec("second.yaml", "/api/v1", "/items");
    var mojo = mojo(List.of(first.toFile(), second.toFile()), tempDir.resolve("combined.yaml"));

    assertThatThrownBy(mojo::execute)
      .isInstanceOf(MojoExecutionException.class)
      .hasMessageContaining("Duplicate combined path /api/v1/items");
  }

  @Test
  void failsOnAbsoluteServerUrl() throws Exception {
    var first = writeSpec("first.yaml", "https://example.com/api", "/items");
    var mojo = mojo(List.of(first.toFile()), tempDir.resolve("combined.yaml"));

    assertThatThrownBy(mojo::execute)
      .isInstanceOf(MojoExecutionException.class)
      .hasMessageContaining("Only relative server URL prefixes are supported");
  }

  @Test
  void writesJsonWhenOutputExtensionIsJson() throws Exception {
    var first = writeSpec("first.yaml", "/api/first", "/items");
    var output = tempDir.resolve("combined.json");
    var mojo = mojo(List.of(first.toFile()), output);

    mojo.execute();

    assertThat(Files.readString(output)).startsWith("{");
    assertThat(new OpenAPIV3Parser().read(output.toString()).getPaths())
      .containsKey("/api/first/items");
  }

  private Path writeSpec(String fileName, String server, String path) throws Exception {
    var file = tempDir.resolve(fileName);
    Files.writeString(file, spec(server, path, "string"));
    return file;
  }

  private Path writeSecuritySpec(String fileName, String server, String header) throws Exception {
    var file = tempDir.resolve(fileName);
    Files.writeString(file, String.join("\n",
      "openapi: 3.0.3",
      "info:",
      "  title: Test API",
      "  version: '1'",
      "servers:",
      "  - url: " + server,
      "security:",
      "  - apiKey: []",
      "paths:",
      "  /items:",
      "    get:",
      "      responses:",
      "        '204':",
      "          description: No content",
      "components:",
      "  securitySchemes:",
      "    apiKey:",
      "      type: apiKey",
      "      in: header",
      "      name: " + header,
      ""));
    return file;
  }

  private static String spec(String server, String path, String schemaType) {
    return String.join("\n",
      "openapi: 3.0.3",
      "info:",
      "  title: Test API",
      "  version: '1'",
      "servers:",
      "  - url: " + server,
      "paths:",
      "  " + path + ":",
      "    get:",
      "      responses:",
      "        '200':",
      "          description: OK",
      "          content:",
      "            application/json:",
      "              schema:",
      "                $ref: '#/components/schemas/Machine'",
      "components:",
      "  schemas:",
      "    Machine:",
      "      type: " + schemaType,
      "");
  }

  private static String pageSpec(String server, String itemType) {
    return String.join("\n",
      "openapi: 3.0.3",
      "info:",
      "  title: Test API",
      "  version: '1'",
      "servers:",
      "  - url: " + server,
      "paths:",
      "  /items:",
      "    get:",
      "      responses:",
      "        '200':",
      "          description: OK",
      "          content:",
      "            application/json:",
      "              schema:",
      "                $ref: '#/components/schemas/Page'",
      "components:",
      "  schemas:",
      "    Page:",
      "      type: object",
      "      properties:",
      "        item:",
      "          $ref: '#/components/schemas/Item'",
      "    Item:",
      "      type: " + itemType,
      "");
  }

  private CombineMojo mojo(List<java.io.File> inputs, Path output) throws Exception {
    var mojo = new CombineMojo();
    set(mojo, "inputSpecs", inputs);
    set(mojo, "outputFile", output.toFile());
    return mojo;
  }

  private static void set(Object target, String fieldName, Object value) throws Exception {
    Field field = CombineMojo.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    field.set(target, value);
  }
}
