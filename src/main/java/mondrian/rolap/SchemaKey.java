/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2012-2012 Pentaho and others
// All Rights Reserved.
*/
package mondrian.rolap;

import mondrian.olap.Util;
import mondrian.util.ByteString;
import mondrian.util.Pair;

/**
 * Key for an instance of a schema. Schemas are equivalent if they have
 * equivalent metadata content and underlying SQL database connection.
 * Equivalent schemas can share the same cache, including a distributed
 * cache.
 */
class SchemaKey
    extends Pair<SchemaContentKey, ConnectionKey>
{
    /** Creates a schema key. */
    SchemaKey(
        SchemaContentKey schemaContentKey,
        ConnectionKey connectionKey)
    {
        super(schemaContentKey, connectionKey);
        assert schemaContentKey != null;
        assert connectionKey != null;
    }

    /**
     * Returns a checksum of the content of a schema and the database that it
     * is used with. Cells may be shared between schemas with the same one.
     *
     * @param contentChecksum Checksum of the text of the schema
     */
    ByteString checksum(ByteString contentChecksum) {
        return new ByteString(
            Util.digestSha256(contentChecksum + ";" + right));
    }
}

// End SchemaKey.java
