/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import java.util.Map;

import com.microjainslee.api.ProfileAbstractCmp;
import com.microjainslee.api.ProfileID;

/**
 * A row whose class this node does not know yet: another node created it, or it was read
 * back from the durable store. Reaches every stored field by name.
 */
final class GenericProfile extends ProfileAbstractCmp {

    private final InMemoryProfileFacility facility;

    GenericProfile(InMemoryProfileFacility facility, String tableName, String profileName) {
        this.facility = facility;
        bindProfile(tableName, profileName);
    }

    @Override
    public Object getCmpField(String fieldName) {
        return facility.readField(getProfileID(), fieldName);
    }

    @Override
    public void setCmpField(String fieldName, Object value) {
        if (fieldName != null) {
            facility.writeField(getProfileID(), fieldName, value);
        }
    }

    @Override
    public String[] getCmpFieldNames() {
        ProfileID id = getProfileID();
        InMemoryProfileTable table = facility.findTableInternal(id.getProfileTableName());
        Map<String, Object> fields = table == null ? null : table.snapshotFields(id.getProfileName());
        return fields == null ? new String[0] : fields.keySet().toArray(new String[0]);
    }
}
