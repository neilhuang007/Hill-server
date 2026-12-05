package org.thehill.hill175.download;

final class DownloadTerms {
    static final String VERSION = "2026-12-05";
    static final String ACCEPT_EVENT = "TERMS_ACCEPTED_" + VERSION;
    static final String TEXT = "Hill campus download terms (" + VERSION + ")\n"
            + "Use your personal campus copy only for your own private, noncommercial play. Do not give anyone the link or map, upload it, publish it online, or run a public server with it. This includes edited copies and extracts.\n"
            + "Follow Hill’s conduct rules. Do not create or share harassing, hateful, sexual, or otherwise inappropriate content using the map, including screenshots and videos. Respect other players’ privacy and their builds.\n"
            + "Your ZIP and world files carry an opaque copy identifier. Hill records your acceptance, game account, map snapshot digest, copy identifier and transfer activity. Small variations in exposed campus stone can also identify the issued account in screenshots. Hill records which areas were marked. A match identifies a source copy. Identifying who took or shared an image requires additional evidence.";

    private DownloadTerms() { }
}
