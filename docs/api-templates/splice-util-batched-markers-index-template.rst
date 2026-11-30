..
   Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
..
   SPDX-License-Identifier: Apache-2.0

.. _package-batched-markers:

splice-util-batched-markers docs
================================

.. warning::

   This package is deprecated. From version 2.0.0 on, ``BatchedMarkersProxy_CreateMarkers``
   and ``BatchedMarkersProxy_CreateMarkersV2`` no longer create ``FeaturedAppActivityMarker`` contracts;
   they only check their arguments. Any contract ID can be passed in as the featured app right,
   as it is not used anymore.
   Deploy version 2.0.0 if you still need these choices after traffic-based app rewards are activated.
   Use :ref:`splice-util-token-standard-wallet <package-splice-util-token-standard-wallet>` for batch operations instead.

Up to version 1.x, this package provided the ``BatchedMarkersProxy`` contract which can
be used to create a batch of ``FeaturedAppActivityMarkers`` in a
transaction with a single view which is more efficient to process. To
use it first create one long-lived ``BatchedMarkersProxy`` contract
and then use ``BatchedMarkersProxy_CreateMarkers`` to create the
actual markers. Note that for this to work all beneficiaries and the
provider must have vetted the DAR.

.. toctree::
   :maxdepth: 3
   :titlesonly:

{{{body}}}
