package basementhost.randomchad.velocity.config;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

final class YamlFiles {
	private static final int MAX_FILE_BYTES = 1_048_576;

	private YamlFiles() {}

	static Map<String, Object> read(InputStream input) throws IOException {
		byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
		if (bytes.length > MAX_FILE_BYTES) {
			throw new IllegalArgumentException("YAML file exceeds 1 MiB");
		}
		return parse(new String(bytes, StandardCharsets.UTF_8));
	}

	static Map<String, Object> parse(String source) {
		LoaderOptions options = new LoaderOptions();
		options.setAllowDuplicateKeys(false);
		options.setMaxAliasesForCollections(0);
		options.setNestingDepthLimit(32);
		options.setCodePointLimit(MAX_FILE_BYTES);
		try {
			DumperOptions dump = new DumperOptions();
			Object yaml = new Yaml(new SafeConstructor(options), new Representer(dump), dump, options).load(source);
			return yaml == null ? new LinkedHashMap<>() : mapping(yaml, "the YAML root");
		} catch (MarkedYAMLException e) {
			String line = e.getProblemMark() == null ? "" : " at line " + (e.getProblemMark().getLine() + 1);
			throw new IllegalArgumentException("Invalid YAML" + line);
		} catch (YAMLException e) {
			throw new IllegalArgumentException("Invalid YAML");
		}
	}

	static String dump(Map<String, Object> values) {
		DumperOptions options = new DumperOptions();
		options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
		return new Yaml(options).dump(values);
	}

	static Map<String, Object> mapping(Object value, String path) {
		if (!(value instanceof Map<?, ?> raw)) {
			throw new IllegalArgumentException("Expected a mapping at " + path);
		}
		Map<String, Object> result = new LinkedHashMap<>();
		raw.forEach((key, child) -> {
			if (!(key instanceof String text)) {
				throw new IllegalArgumentException("Expected a string key at " + path);
			}
			result.put(text, child);
		});
		return result;
	}
}
