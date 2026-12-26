package io.mateu.workflow.worker.camel;

import io.mateu.workflow.worker.camel.CamelPayloads.Format;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CamelPayloadsTest {

    @Test
    void textIsSentAsItIsUnlessItIsJsonForXmlOrCsv() {
        for (var format : Format.values()) {
            assertThat(CamelPayloads.write("<a/>", format, null)).isEqualTo("<a/>");
        }
        assertThat(CamelPayloads.write("[{\"id\":1}]", Format.JSON, null)).isEqualTo("[{\"id\":1}]");
        assertThat(CamelPayloads.write("[{\"id\":1}]", Format.CSV, null)).isEqualTo("id\n1\n");
        assertThat(CamelPayloads.write("{\"id\":1}", Format.XML, "o")).isEqualTo("<o><id>1</id></o>");
        assertThat(CamelPayloads.write("[not json", Format.CSV, null)).isEqualTo("[not json");
    }

    @Test
    void xmlBothWays() {
        var order = new LinkedHashMap<String, Object>();
        order.put("id", "P-1");
        order.put("amount", 250);
        var xml = CamelPayloads.write(order, Format.XML, "order");
        assertThat(xml).isEqualTo("<order><id>P-1</id><amount>250</amount></order>");
        assertThat(CamelPayloads.write(Map.of("a", 1), Format.XML, null)).startsWith("<message>");

        assertThat(CamelPayloads.read("<order><id>P-1</id><line>1</line><line>2</line></order>", Format.XML))
                .isEqualTo(Map.of("id", "P-1", "line", List.of("1", "2")));
        assertThatThrownBy(() -> CamelPayloads.read("not <xml", Format.XML)).hasMessageContaining("not XML");
    }

    @Test
    void anXmlBodyCannotReachOutThroughEntities(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var secret = java.nio.file.Files.writeString(dir.resolve("secret.txt"), "TOP-SECRET");
        var xxe = "<?xml version=\"1.0\"?><!DOCTYPE order [<!ENTITY s SYSTEM \"" + secret.toUri() + "\">]>"
                + "<order><id>&s;</id></order>";
        Object read;
        try {
            read = CamelPayloads.read(xxe, Format.XML);
        } catch (IllegalArgumentException refused) {
            return; // refusing the document is fine too
        }
        assertThat(String.valueOf(read)).doesNotContain("TOP-SECRET");
    }

    @Test
    void csvBothWays() {
        var rows = List.of(row("id", 1, "customer", "Smith"), row("id", 2, "customer", "Jones, Ltd"));
        assertThat(CamelPayloads.write(rows, Format.CSV, null))
                .isEqualTo("id,customer\n1,Smith\n2,\"Jones, Ltd\"\n");
        assertThat(CamelPayloads.write(row("id", 3), Format.CSV, null)).isEqualTo("id\n3\n");

        assertThat(CamelPayloads.read("id,customer\n1,Smith\n2,\"Jones, Ltd\"\n", Format.CSV))
                .isEqualTo(List.of(Map.of("id", "1", "customer", "Smith"), Map.of("id", "2", "customer", "Jones, Ltd")));
        assertThatThrownBy(() -> CamelPayloads.write(List.of(1, 2), Format.CSV, null)).hasMessageContaining("list of objects");
        assertThatThrownBy(() -> CamelPayloads.write(42, Format.CSV, null)).hasMessageContaining("list of objects");
    }

    @Test
    void jsonAndText() {
        assertThat(CamelPayloads.write(Map.of("a", 1), Format.JSON, null)).isEqualTo("{\"a\":1}");
        assertThat(CamelPayloads.write(List.of(1), Format.TEXT, null)).isEqualTo("[1]");
        assertThat(CamelPayloads.read("{\"a\": 1}", Format.JSON)).isEqualTo(Map.of("a", 1));
        assertThat(CamelPayloads.read("{oops", Format.JSON)).isEqualTo("{oops");
        assertThat(CamelPayloads.read("plain", Format.JSON)).isEqualTo("plain");
        assertThat(CamelPayloads.read("{\"a\": 1}", Format.TEXT)).isEqualTo("{\"a\": 1}");
        assertThat(CamelPayloads.read(null, Format.XML)).isNull();
    }

    private static Map<String, Object> row(Object... keyValues) {
        var row = new LinkedHashMap<String, Object>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }

    /** Text that only begins as JSON is the text it is: read, and written to the other formats, whole. */
    @org.junit.jupiter.api.Test
    void aBodyThatOnlyBeginsAsJsonIsKeptWhole() {
        for (var text : new String[] {"[4711] Login fails on Safari", "{\"order\":1}\n{\"order\":2}"}) {
            org.assertj.core.api.Assertions.assertThat(CamelPayloads.read(text, Format.JSON)).isEqualTo(text);
            org.assertj.core.api.Assertions.assertThat(CamelPayloads.write(text, Format.CSV, null)).isEqualTo(text);
        }
    }
}
