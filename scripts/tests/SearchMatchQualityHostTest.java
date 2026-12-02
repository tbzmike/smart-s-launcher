package fr.neamar.kiss.searcher;

public final class SearchMatchQualityHostTest {
    private static void check(boolean result) {
        if (!result) throw new AssertionError("Search match ordering");
    }
    public static void main(String[] args) {
        check(SearchMatchQuality.rank("wifi", "wifi", "wifi") > SearchMatchQuality.rank("wifi", "wifi analyzer", "wifi analyzer"));
        check(SearchMatchQuality.rank("network settings", "network settings", "network settings") > SearchMatchQuality.rank("network settings", "network manager", "network manager settings"));
        check(SearchMatchQuality.rank("battery saver", "saver battery", "saver battery") > SearchMatchQuality.rank("battery saver", "battery", "battery"));
        check(SearchMatchQuality.rank("wifi", "weather", "weather") == 0);
        check(SearchMatchQuality.normalize("Wi-Fi Settings").equals("wi fi settings"));
        System.out.println("SearchMatchQualityHostTest passed");
    }
}
