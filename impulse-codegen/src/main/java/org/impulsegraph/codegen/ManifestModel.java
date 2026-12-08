package org.impulsegraph.codegen;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ManifestModel {
	public String graphName;
	public String version;
	@JsonProperty("package")
	public String packageName;
	public Map<String, DomainDef> nodes;
	public Map<String, TablespaceDef> tablespaces;
	public Map<String, DomainDef> domains;
	public Map<String, RelationDef> relations;

	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class TablespaceDef {
		public String file;
		public String description;
		public String mode;
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class DomainDef {
		public String tablespace;
		@JsonDeserialize(using = AttributesDeserializer.class)
		public Map<String, String> attributes;
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class RelationDef {
		public String source;
		public String target;
		public String tablespace;
		@JsonDeserialize(using = AttributesDeserializer.class)
		public Map<String, String> attributes;
		public Object direction;
		public String inverseAlias;
		public String cardinality;
	}

	static final class AttributesDeserializer extends JsonDeserializer<Map<String, String>> {
		@Override
		public Map<String, String> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
			Map<String, String> result = new LinkedHashMap<>();
			if (p.currentToken() != JsonToken.START_OBJECT) {
				return result;
			}
			JsonToken token;
			while ((token = p.nextToken()) != null && token != JsonToken.END_OBJECT) {
				String attrName = p.currentName();
				JsonToken valToken = p.nextToken();
				if (valToken == null) {
					throw new JsonEOFException(p, JsonToken.END_OBJECT,
							"Unexpected end-of-input while reading value for attribute '" + attrName + "'");
				}
				if (valToken == JsonToken.START_OBJECT) {
					String typeText = "OBJECT";
					JsonToken inner;
					while ((inner = p.nextToken()) != null && inner != JsonToken.END_OBJECT) {
						String field = p.currentName();
						JsonToken fieldVal = p.nextToken();
						if (fieldVal == null) {
							throw new JsonEOFException(p, JsonToken.END_OBJECT,
									"Unexpected end-of-input while reading metadata for attribute '" + attrName + "'");
						}
						if ("type".equals(field) && fieldVal != JsonToken.VALUE_NULL && fieldVal.isScalarValue()) {
							typeText = p.getText();
						} else if (fieldVal == JsonToken.START_OBJECT || fieldVal == JsonToken.START_ARRAY) {
							p.skipChildren();
						}
					}
					if (inner == null) {
						throw new JsonEOFException(p, JsonToken.END_OBJECT,
								"Unexpected end-of-input before closing metadata object for attribute '" + attrName
										+ "'");
					}
					result.put(attrName, typeText);
				} else if (valToken == JsonToken.START_ARRAY) {
					p.skipChildren();
					result.put(attrName, "OBJECT");
				} else if (valToken == JsonToken.VALUE_NULL) {
					result.put(attrName, "OBJECT");
				} else {
					result.put(attrName, p.getText());
				}
			}
			if (token == null) {
				throw new JsonEOFException(p, JsonToken.END_OBJECT,
						"Unexpected end-of-input before closing attributes object");
			}
			return result;
		}
	}
}
