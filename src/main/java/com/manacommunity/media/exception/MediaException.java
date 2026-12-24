package com.manacommunity.media.exception;

import com.manacommunity.common.exception.InvalidInputException;

/** The request breaks a media rule (400). A file the caller may not see is a 404 instead. */
public class MediaException extends InvalidInputException {

    public MediaException(String message) {
        super(message);
    }
}
