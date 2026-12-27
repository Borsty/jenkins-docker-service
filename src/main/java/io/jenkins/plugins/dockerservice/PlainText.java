package io.jenkins.plugins.dockerservice;

import hudson.console.LineTransformationOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Removes the escape sequences for colors, which a page cannot show. */
class PlainText extends LineTransformationOutputStream.Delegating {
    private static final Pattern ESCAPE = Pattern.compile("\u001B\\[[0-9;?]*[A-Za-z]");

    PlainText(OutputStream out) {
        super(out);
    }

    @Override
    protected void eol(byte[] bytes, int length) throws IOException {
        String line = new String(bytes, 0, length, StandardCharsets.UTF_8);
        out.write(ESCAPE.matcher(line).replaceAll("").getBytes(StandardCharsets.UTF_8));
    }
}
