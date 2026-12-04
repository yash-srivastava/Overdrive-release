package com.overdrive.rails.models;

/** Core to a launcher, one way: model files that changed. */
oneway interface IRailsModelsListener {
    /** Model id finished downloading and passed its checks: IRailsModels.open(id) now returns it. */
    void onModelReady(String id);
}
