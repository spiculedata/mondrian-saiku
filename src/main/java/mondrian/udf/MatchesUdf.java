/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2006-2009 Pentaho and others
// All Rights Reserved.
*/
package mondrian.udf;

import mondrian.olap.Evaluator;
import mondrian.olap.MondrianProperties;
import mondrian.olap.Syntax;
import mondrian.olap.type.*;
import mondrian.resource.MondrianResource;
import mondrian.server.CancelCheck;
import mondrian.spi.UserDefinedFunction;

import java.util.regex.Pattern;

/**
 * User-defined function <code>MATCHES</code>.
 *
 * @author schoi
 */
public class MatchesUdf implements UserDefinedFunction {

    public Object execute(Evaluator evaluator, Argument[] arguments) {
        Object arg0 = arguments[0].evaluateScalar(evaluator);
        Object arg1 = arguments[1].evaluateScalar(evaluator);

        return matches((String) arg1, (String) arg0);
    }

    private static boolean matches(String regex, String string) {
        final int limit = MondrianProperties.instance().MatchesTimeout.get();
        try {
            return Pattern.matches(regex, new LimitedSequence(string, limit));
        } catch (StackOverflowError e) {
            throw new IllegalArgumentException(
                "The regular expression is too complex for this string");
        }
    }

    /**
     * String that can be read for a limited time. Some regular expressions
     * need years for a short string, and {@link Pattern} has no limit.
     */
    private static class LimitedSequence implements CharSequence {
        private static final int INTERVAL = 1024;

        private final CharSequence string;
        private final int limitMillis;
        private final long start = System.nanoTime();
        private final CancelCheck check = CancelCheck.ofCurrentQuery();
        private int count;

        LimitedSequence(CharSequence string, int limitMillis) {
            this.string = string;
            this.limitMillis = limitMillis;
        }

        public char charAt(int index) {
            check.step();
            if (++count >= INTERVAL) {
                count = 0;
                if (limitMillis > 0
                    && System.nanoTime() - start > limitMillis * 1000000L)
                {
                    throw MondrianResource.instance().MatchLimitExceeded.ex(
                        limitMillis);
                }
            }
            return string.charAt(index);
        }

        public int length() {
            return string.length();
        }

        public CharSequence subSequence(int start, int end) {
            return string.subSequence(start, end);
        }

        public String toString() {
            return string.toString();
        }
    }

    public String getDescription() {
        return "Returns true if the string matches the regular expression.";
    }

    public String getName() {
        return "MATCHES";
    }

    public Type[] getParameterTypes() {
        return new Type[] {
            new StringType(),
            new StringType()
        };
    }

    public String[] getReservedWords() {
        // This function does not require any reserved words.
        return null;
    }

    public Type getReturnType(Type[] parameterTypes) {
        return new BooleanType();
    }

    public Syntax getSyntax() {
        return Syntax.Infix;
    }

}

// End MatchesUdf.java
