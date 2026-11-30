package edu.gemini.isd.scorpio;

import edu.gemini.aspen.giapi.status.StatusHandler;
import edu.gemini.isd.scorpio.config.ConfigurationReader;
import edu.gemini.isd.scorpio.controller.WebsocketController;
import edu.gemini.isd.scorpio.handler.StatusCacheHandler;
import edu.gemini.isd.scorpio.repository.StatusRepository;

import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * Scorpio ISD backend: caches the configured status items and streams them over a websocket.
 */
public class ScorpioIsd {
    private static final Logger LOG = Logger.getLogger(ScorpioIsd.class.getName());

    private final StatusCacheHandler statusHandler;
    private final WebsocketController websocketController;
    private final int port;

    public ScorpioIsd(Path statusItemsFile, int port) {
        this.port = port;
        this.statusHandler = new StatusCacheHandler(ConfigurationReader.loadStatusItems(statusItemsFile), new StatusRepository());
        this.websocketController = new WebsocketController(statusHandler);
    }

    public StatusHandler getStatusHandler() {
        return statusHandler;
    }

    public void start() {
        websocketController.start(port);
        LOG.info("scorpio-isd: started on port " + port);
    }

    public void stop() {
        websocketController.stop();
        LOG.info("scorpio-isd: stopped");
    }
}
