package edu.gemini.giapi.tool.arguments;

import edu.gemini.giapi.tool.parser.AbstractArgument;

/**
 * The file an observation event refers to
 */
public class FileNameArgument extends AbstractArgument {

    private String fileName;

    public FileNameArgument() {
        super("fileName");
    }

    public boolean requireParameter() {
        return true;
    }

    public void parseParameter(String arg) {
        fileName = arg;
    }

    public String getInvalidArgumentMsg() {
        return "What value? Try -fileName <fileName>";
    }

    public String getFileName() {
        return fileName;
    }
}
