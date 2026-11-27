package com.premisave.listing.settings;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/** Everything this service lets an administrator change, and which requests each feature switch stops. */
@Component
public class SettingsCatalog {

    /** A request the feature switch stops while it is off. [method] is * for any method. A path that starts with = must match exactly. */
    public record FeatureRoute(String method, String pathPrefix, String feature, String message) {
        boolean matches(String requestMethod, String path) {
            if (!"*".equals(method) && !method.equalsIgnoreCase(requestMethod)) {
                return false;
            }
            if (pathPrefix.startsWith("=")) {
                return path.equals(pathPrefix.substring(1));
            }
            return path.equals(pathPrefix) || path.startsWith(pathPrefix + "/");
        }
    }

    private final List<SettingDef> settings = List.of(
            SettingDef.url("auth.service.url", "Auth service address", "Addresses", "Where the auth service can be reached.", "AUTH_SERVICE_URL", false),
            SettingDef.url("wallet.service.url", "Wallet service address", "Addresses", "Where the wallet service can be reached.", "WALLET_SERVICE_URL", false),
            SettingDef.url("frontend.url", "Web app address", "Addresses", "Where the web app is served.", "FRONTEND_URL", false),
            SettingDef.url("storage.public-base-url", "Public file address", "Addresses", "The address listing pictures are served from.", "STORAGE_PUBLIC_BASE_URL", false),
            SettingDef.url("frankfurter.base-url", "Exchange rate service address", "Addresses", "Where exchange rates are fetched.", "FRANKFURTER_BASE_URL", false),
            SettingDef.text("cors.allowed-origins", "Allowed web origins", "Addresses", "Websites that may call this service, separated by commas.", "CORS_ALLOWED_ORIGINS", false),
            SettingDef.text("email.support", "Support email", "Addresses", "Shown to people who need help.", "SUPPORT_EMAIL", false),
            SettingDef.flag("escrow.enabled", "Hold booking money in escrow", "Bookings", "Keep a booking payment safe until the stay is completed.", "ESCROW_ENABLED", false),
            SettingDef.number("escrow.release-delay-hours", "Escrow release delay (hours)", "Bookings", "How long after check out the money is released.", "ESCROW_RELEASE_DELAY_HOURS", false),
            SettingDef.feature("feature.bookings", "Bookings", "Guests can make new bookings."),
            SettingDef.feature("feature.listing-posting", "New listings", "Owners can post new listings.")
    );

    private final List<FeatureRoute> routes = List.of(
            new FeatureRoute("POST", "/bookings", "feature.bookings", "Bookings are switched off for now. Please try again later."),
            new FeatureRoute("POST", "=/listings", "feature.listing-posting", "Posting new listings is switched off for now. Please try again later.")
    );

    public List<SettingDef> all() {
        return settings;
    }

    public Optional<SettingDef> find(String key) {
        return settings.stream().filter(d -> d.key().equals(key)).findFirst();
    }

    public List<FeatureRoute> routes() {
        return routes;
    }
}
