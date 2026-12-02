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
        int settingApps = SearchMatchQuality.rank("apps", "setting apps", "setting apps");
        int myApps = SearchMatchQuality.rank("apps", "my apps", "my apps");
        check(settingApps == myApps && settingApps == 4);
        check(settingApps > SearchMatchQuality.rank("apps", "appstore", "appstore"));
        check(settingApps > SearchMatchQuality.rank("apps", "weather", "weather apps"));
        check(SearchMatchQuality.rank("setting apps", "apps setting", "apps setting") == 4);
        check(SearchMatchQuality.rank("apps", "apps", "apps") > settingApps);
        System.out.println("SearchMatchQualityHostTest passed");
    }
}
