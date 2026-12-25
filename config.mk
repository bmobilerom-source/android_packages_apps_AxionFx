# BMobile FX — AxionFx-based global audio engine (HIDL legacy on Pixel 3 XL).
# Keep stock Lineage AudioFX excluded; this package overrides MusicFX/AudioFX.
PRODUCT_PACKAGES += \
    AxionFx \
    libaxionfx_legacy

PRODUCT_ARTIFACT_PATH_REQUIREMENT_ALLOWED_LIST += \
    vendor/lib/soundfx/libaxionfx_legacy.so \
    vendor/lib64/soundfx/libaxionfx_legacy.so

# Branding Studio ROM apps page: drop unchecked packages from this makefile's list.
-include vendor/branding/filter-packages.mk
