import java.text.*; import java.time.*; import java.time.format.*; import java.util.*;
public class Locales { public static void main(String[] a) {
  for (String tag : a[0].split(",")) { Locale l = Locale.forLanguageTag(tag);
    System.out.println(tag + "|" + l.getDisplayName(l) + "|" + l.getDisplayCountry(Locale.FRENCH) + "|" + NumberFormat.getInstance(l).format(1234567.5) + "|" + DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(l).format(LocalDate.of(2026,12,31))); }
  System.err.println("default=" + Locale.getDefault() + " max=" + Runtime.getRuntime().maxMemory());
} }
