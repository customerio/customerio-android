package io.customer.android.sample.java_layout.data.model;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.HashMap;
import java.util.Map;

import io.customer.android.sample.java_layout.BuildConfig;
import io.customer.android.sample.java_layout.support.Optional;
import io.customer.android.sample.java_layout.utils.StringUtils;
import io.customer.datapipelines.config.ScreenView;
import io.customer.datapipelines.extensions.RegionExtKt;
import io.customer.location.LocationTrackingMode;
import io.customer.messaginginapp.type.ModalPresentation;
import io.customer.sdk.core.util.CioLogLevel;
import io.customer.sdk.data.model.Region;

/**
 * Data class to hold SDK configurations. This is only required by sample app for testing purpose.
 */
public class CustomerIOSDKConfig {
    private static class Keys {
        static final String CDP_API_KEY = "cio_sdk_cdp_api_key";
        static final String SITE_ID = "cio_sdk_site_id";
        static final String API_HOST = "cio_sdk_api_host";
        static final String CDN_HOST = "cio_sdk_cdn_host";
        static final String TRACK_SCREENS = "cio_sdk_track_screens";
        static final String TRACK_DEVICE_ATTRIBUTES = "cio_sdk_track_device_attributes";
        static final String LOG_LEVEL = "cio_sdk_log_level";
        static final String REGION = "cio_sdk_region";
        static final String SCREEN_VIEW_USE = "cio_sdk_screen_view_use";
        static final String TRACK_APPLICATION_LIFECYCLE = "cio_sdk_track_application_lifecycle";
        static final String TEST_MODE_ENABLED = "cio_sdk_test_mode";
        static final String IN_APP_MESSAGING_ENABLED = "cio_sdk_in_app_messaging_enabled";
        static final String LOCATION_TRACKING_MODE = "cio_sdk_location_tracking_mode";
        static final String MESSAGE_DISPLAY_PAUSED = "cio_sdk_message_display_paused";
        static final String MODAL_PRESENTATION = "cio_sdk_modal_presentation";
    }

    public static CustomerIOSDKConfig getDefaultConfigurations() {
        return new CustomerIOSDKConfig(BuildConfig.CDP_API_KEY,
                BuildConfig.SITE_ID,
                RegionExtKt.apiHost(Region.US.INSTANCE),
                RegionExtKt.cdnHost(Region.US.INSTANCE),
                true,
                true,
                CioLogLevel.DEBUG,
                Region.US.INSTANCE,
                ScreenView.All.INSTANCE,
                true,
                false,
                true,
                LocationTrackingMode.MANUAL,
                ModalPresentation.ACTIVITY,
                false);
    }

    @NonNull
    public static Optional<CustomerIOSDKConfig> fromMap(@NonNull Map<String, String> bundle) {
        String cdpApiKey = bundle.get(Keys.CDP_API_KEY);
        String siteId = bundle.get(Keys.SITE_ID);
        if (TextUtils.isEmpty(cdpApiKey) || TextUtils.isEmpty(siteId)) {
            return Optional.empty();
        }

        CustomerIOSDKConfig defaultConfig = getDefaultConfigurations();
        String apiHost = bundle.get(Keys.API_HOST);
        String cdnHost = bundle.get(Keys.CDN_HOST);
        boolean screenTrackingEnabled = StringUtils.parseBoolean(bundle.get(Keys.TRACK_SCREENS), defaultConfig.screenTrackingEnabled);
        boolean deviceAttributesTrackingEnabled = StringUtils.parseBoolean(bundle.get(Keys.TRACK_DEVICE_ATTRIBUTES), defaultConfig.deviceAttributesTrackingEnabled);
        CioLogLevel logLevel = CioLogLevel.Companion.getLogLevel(bundle.get(Keys.LOG_LEVEL), CioLogLevel.DEBUG);
        Region region = Region.Companion.getRegion(bundle.get(Keys.REGION), Region.US.INSTANCE);
        ScreenView screenViewUse = ScreenView.Companion.getScreenView(bundle.get(Keys.SCREEN_VIEW_USE));
        boolean applicationLifecycleTrackingEnabled = StringUtils.parseBoolean(bundle.get(Keys.TRACK_APPLICATION_LIFECYCLE), defaultConfig.applicationLifecycleTrackingEnabled);
        boolean testModeEnabled = StringUtils.parseBoolean(bundle.get(Keys.TEST_MODE_ENABLED), defaultConfig.testModeEnabled);
        boolean inAppMessagingEnabled = StringUtils.parseBoolean(bundle.get(Keys.IN_APP_MESSAGING_ENABLED), defaultConfig.inAppMessagingEnabled);
        LocationTrackingMode locationTrackingMode = parseLocationTrackingMode(bundle.get(Keys.LOCATION_TRACKING_MODE), defaultConfig.locationTrackingMode);
        ModalPresentation modalPresentation = parseModalPresentation(bundle.get(Keys.MODAL_PRESENTATION), defaultConfig.modalPresentation);

        CustomerIOSDKConfig config = new CustomerIOSDKConfig(cdpApiKey,
                siteId,
                apiHost,
                cdnHost,
                screenTrackingEnabled,
                deviceAttributesTrackingEnabled,
                logLevel,
                region,
                screenViewUse,
                applicationLifecycleTrackingEnabled,
                testModeEnabled,
                inAppMessagingEnabled,
                locationTrackingMode,
                modalPresentation,
                StringUtils.parseBoolean(bundle.get(Keys.MESSAGE_DISPLAY_PAUSED), defaultConfig.messageDisplayPaused));
        return Optional.of(config);
    }

    @NonNull
    private static LocationTrackingMode parseLocationTrackingMode(@Nullable String name, @NonNull LocationTrackingMode fallback) {
        if (TextUtils.isEmpty(name)) {
            return fallback;
        }
        try {
            return LocationTrackingMode.valueOf(name);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    @NonNull
    private static ModalPresentation parseModalPresentation(@Nullable String name, @NonNull ModalPresentation fallback) {
        if (TextUtils.isEmpty(name)) {
            return fallback;
        }
        try {
            return ModalPresentation.valueOf(name);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    @NonNull
    public static Map<String, String> toMap(@NonNull CustomerIOSDKConfig config) {
        Map<String, String> bundle = new HashMap<>();
        bundle.put(Keys.CDP_API_KEY, config.cdpApiKey);
        bundle.put(Keys.SITE_ID, config.siteId);
        bundle.put(Keys.API_HOST, config.apiHost);
        bundle.put(Keys.CDN_HOST, config.cdnHost);
        bundle.put(Keys.TRACK_SCREENS, StringUtils.fromBoolean(config.screenTrackingEnabled));
        bundle.put(Keys.TRACK_DEVICE_ATTRIBUTES, StringUtils.fromBoolean(config.deviceAttributesTrackingEnabled));
        bundle.put(Keys.LOG_LEVEL, config.logLevel.name());
        bundle.put(Keys.REGION, config.getRegion().getCode());
        bundle.put(Keys.SCREEN_VIEW_USE, config.getScreenViewUse().getName());
        bundle.put(Keys.TRACK_APPLICATION_LIFECYCLE, StringUtils.fromBoolean(config.applicationLifecycleTrackingEnabled));
        bundle.put(Keys.TEST_MODE_ENABLED, StringUtils.fromBoolean(config.testModeEnabled));
        bundle.put(Keys.IN_APP_MESSAGING_ENABLED, StringUtils.fromBoolean(config.inAppMessagingEnabled));
        bundle.put(Keys.LOCATION_TRACKING_MODE, config.locationTrackingMode.name());
        bundle.put(Keys.MESSAGE_DISPLAY_PAUSED, StringUtils.fromBoolean(config.messageDisplayPaused));
        bundle.put(Keys.MODAL_PRESENTATION, config.modalPresentation.name());
        return bundle;
    }

    @NonNull
    private final String cdpApiKey;
    @NonNull
    private final String siteId;
    @Nullable
    private final String apiHost;
    @Nullable
    private final String cdnHost;
    private final boolean screenTrackingEnabled;
    private final boolean deviceAttributesTrackingEnabled;
    @NonNull
    private final CioLogLevel logLevel;
    @NonNull
    private final Region region;
    private final ScreenView screenViewUse;
    private final boolean applicationLifecycleTrackingEnabled;
    private final boolean testModeEnabled;
    private final boolean inAppMessagingEnabled;
    private final boolean messageDisplayPaused;
    @NonNull
    private final LocationTrackingMode locationTrackingMode;
    @NonNull
    private final ModalPresentation modalPresentation;

    public CustomerIOSDKConfig(@NonNull String cdpApiKey,
                               @NonNull String siteId,
                               @Nullable String apiHost,
                               @Nullable String cdnHost,
                               boolean screenTrackingEnabled,
                               boolean deviceAttributesTrackingEnabled,
                               @NonNull CioLogLevel logLevel,
                               @NonNull Region region,
                               @NonNull ScreenView screenViewUse,
                               boolean applicationLifecycleTrackingEnabled,
                               boolean testModeEnabled,
                               boolean inAppMessagingEnabled,
                               @NonNull LocationTrackingMode locationTrackingMode,
                               @NonNull ModalPresentation modalPresentation,
                               boolean messageDisplayPaused) {
        this.cdpApiKey = cdpApiKey;
        this.siteId = siteId;
        this.apiHost = apiHost;
        this.cdnHost = cdnHost;
        this.screenTrackingEnabled = screenTrackingEnabled;
        this.deviceAttributesTrackingEnabled = deviceAttributesTrackingEnabled;
        this.logLevel = logLevel;
        this.region = region;
        this.screenViewUse = screenViewUse;
        this.applicationLifecycleTrackingEnabled = applicationLifecycleTrackingEnabled;
        this.testModeEnabled = testModeEnabled;
        this.inAppMessagingEnabled = inAppMessagingEnabled;
        this.locationTrackingMode = locationTrackingMode;
        this.modalPresentation = modalPresentation;
        this.messageDisplayPaused = messageDisplayPaused;
    }

    @NonNull
    public String getCdpApiKey() {
        return cdpApiKey;
    }

    @NonNull
    public String getSiteId() {
        return siteId;
    }

    @Nullable
    public String getApiHost() {
        return apiHost;
    }

    @Nullable
    public String getCdnHost() {
        return cdnHost;
    }

    public boolean isScreenTrackingEnabled() {
        return screenTrackingEnabled;
    }

    public boolean isDeviceAttributesTrackingEnabled() {
        return deviceAttributesTrackingEnabled;
    }

    @NonNull
    public CioLogLevel getLogLevel() {
        return logLevel;
    }

    public boolean isTestModeEnabled() {
        return testModeEnabled;
    }

    public boolean isMessageDisplayPaused() {
        return messageDisplayPaused;
    }

    public boolean isInAppMessagingEnabled() {
        return inAppMessagingEnabled;
    }

    public boolean isApplicationLifecycleTrackingEnabled() {
        return applicationLifecycleTrackingEnabled;
    }

    @NonNull
    public Region getRegion() {
        return region;
    }

    @NonNull
    public ScreenView getScreenViewUse() {
        return screenViewUse;
    }

    @NonNull
    public LocationTrackingMode getLocationTrackingMode() {
        return locationTrackingMode;
    }

    @NonNull
    public ModalPresentation getModalPresentation() {
        return modalPresentation;
    }
}
