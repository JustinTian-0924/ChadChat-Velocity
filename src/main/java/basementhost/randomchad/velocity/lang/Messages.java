package basementhost.randomchad.velocity.lang;

import java.util.Locale;
import java.util.ResourceBundle;

public final class Messages {
	private final ResourceBundle bundle;

	public Messages(String language) {
		Locale locale = "zh_cn".equals(language) ? Locale.SIMPLIFIED_CHINESE : Locale.ROOT;
		bundle = ResourceBundle.getBundle("lang.messages", locale, ResourceBundle.Control.getNoFallbackControl(
				ResourceBundle.Control.FORMAT_PROPERTIES));
	}

	public String get(String key, Object... args) {
		return bundle.getString(key).formatted(args);
	}
}
