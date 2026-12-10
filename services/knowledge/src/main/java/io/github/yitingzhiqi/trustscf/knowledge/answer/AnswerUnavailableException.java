package io.github.yitingzhiqi.trustscf.knowledge.answer;

/** The chat model could not produce an answer; nothing is made up in its place. */
public class AnswerUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AnswerUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
