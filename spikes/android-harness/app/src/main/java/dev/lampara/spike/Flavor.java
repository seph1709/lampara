package dev.lampara.spike;

/**
 * Which app this build is (app/build.gradle.kts): lampara, the Linux desktop and terminal, or
 * Sulo, games only. Sulo sets its Ubuntu up for games without questions (sulo-setup.sh), and
 * its terminal is the hidden Developer screen.
 */
final class Flavor {
    private Flavor() {}

    static final boolean SULO = "sulo".equals(BuildConfig.FLAVOR);
}
