package io.avaje.openapi.generator.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class NameUtilsTest {

  @Test
  void splitsDigitAdjacentCamelCaseBoundaries() {
    assertThat(NameUtils.words("sensor1Value")).containsExactly("sensor1", "Value");
    assertThat(NameUtils.words("sensor1IdleExclude")).containsExactly("sensor1", "Idle", "Exclude");
    assertThat(NameUtils.words("md5Hash")).containsExactly("md5", "Hash");
    assertThat(NameUtils.words("ipV4Address")).containsExactly("ip", "V4", "Address");
  }
}
