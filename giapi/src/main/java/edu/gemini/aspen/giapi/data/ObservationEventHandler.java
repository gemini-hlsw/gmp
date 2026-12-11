package edu.gemini.aspen.giapi.data;

/**
 * A handler that will be invoked whenever a new observation event
 * arrives. 
 */

public interface ObservationEventHandler {

    /**
     * Invoked when a new Observation Event arrives. The framework
     * invokes this method in a separate thread.
     * @param event  Observation Event received
     * @param dataLabel dataLabel associated to this observation event
     * @param fileName name of the file the event refers to. It is the
     *                 name of the dataLabel when the instrument writes one
     *                 file per dataLabel
     */
    void onObservationEvent(ObservationEvent event, DataLabel dataLabel, String fileName);

}
