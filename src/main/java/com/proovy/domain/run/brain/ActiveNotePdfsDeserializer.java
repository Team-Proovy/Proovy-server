package com.proovy.domain.run.brain;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code active_note_pdfs} 역직렬화기: 필드 부재는 빈 목록으로 허용하고, 명시적 {@code null}은 거부한다.
 */
final class ActiveNotePdfsDeserializer extends JsonDeserializer<List<ActiveNotePdf>> {

    @Override
    public List<ActiveNotePdf> deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw MismatchedInputException.from(parser, List.class, "active_note_pdfs must be an array");
        }
        List<ActiveNotePdf> result = new ArrayList<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            result.add(ctxt.readValue(parser, ActiveNotePdf.class));
        }
        return result;
    }

    @Override
    public List<ActiveNotePdf> getNullValue(DeserializationContext ctxt) throws JsonMappingException {
        throw MismatchedInputException.from(ctxt.getParser(), List.class, "active_note_pdfs must not be null");
    }

    @Override
    public Object getAbsentValue(DeserializationContext ctxt) {
        return List.of();
    }
}
