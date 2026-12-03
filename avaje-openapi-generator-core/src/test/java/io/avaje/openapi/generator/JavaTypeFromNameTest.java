package io.avaje.openapi.generator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class JavaTypeFromNameTest {

  @Test
  void parsesGenericTypeAndImportsItsRawType() {
    var type = OpenApiGenerator.Context.javaTypeFromName("java.util.Set<String>");

    assertThat(type.code()).isEqualTo("Set<String>");
    assertThat(type.imports()).containsExactly("java.util.Set");
  }

  @Test
  void parsesQualifiedGenericArgumentsAndCollectsImports() {
    var type = OpenApiGenerator.Context.javaTypeFromName("java.util.Set<my.Foo>");

    assertThat(type.code()).isEqualTo("Set<Foo>");
    assertThat(type.imports()).containsExactlyInAnyOrder("java.util.Set", "my.Foo");
  }

  @Test
  void parsesNestedGenericsAndOmitsJavaLangImports() {
    var type = OpenApiGenerator.Context.javaTypeFromName(
      "java.util.Map<java.lang.String, java.util.List<my.Foo>>");

    assertThat(type.code()).isEqualTo("Map<String, List<Foo>>");
    assertThat(type.imports()).containsExactlyInAnyOrder("java.util.Map", "java.util.List", "my.Foo");
  }

  @Test
  void preservesWildcardAndArrayTypeSyntax() {
    var type = OpenApiGenerator.Context.javaTypeFromName("java.util.List<? extends my.Foo[]>");

    assertThat(type.code()).isEqualTo("List<? extends Foo[]>");
    assertThat(type.imports()).containsExactlyInAnyOrder("java.util.List", "my.Foo");
  }

  @Test
  void rejectsMalformedGenericTypeExpressions() {
    assertThatThrownBy(() -> OpenApiGenerator.Context.javaTypeFromName("java.util.List<String"))
      .isInstanceOf(IllegalArgumentException.class)
      .hasMessage("Invalid Java type expression: java.util.List<String");
  }
}
