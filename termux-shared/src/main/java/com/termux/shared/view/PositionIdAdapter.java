package com.termux.shared.view;

import android.widget.BaseAdapter;

/** Base adapter whose row id is its position, shared by simple list dialogs. */
public abstract class PositionIdAdapter extends BaseAdapter {

    @Override
    public long getItemId(int position) {
        return position;
    }
}
