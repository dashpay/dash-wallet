/*
 * Copyright 2013-2015 the original author or authors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.ui.util;

import android.net.Uri;

import com.google.common.hash.Hashing;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UninitializedMessageException;

import org.dash.wallet.common.payments.bip70.Protos;
import org.bitcoinj.core.Address;
import org.bitcoinj.core.AddressFormatException;
import org.bitcoinj.core.Base58;
import org.bitcoinj.core.DumpedPrivateKey;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.core.PrefixedChecksummedBytes;
import org.bitcoinj.core.ProtocolException;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.VerificationException;
import org.bitcoinj.crypto.BIP38PrivateKey;
import org.bitcoinj.crypto.TrustStoreLoader;
import org.dash.wallet.common.payments.bip70.PaymentProtocol;
import org.dash.wallet.common.payments.bip70.PaymentProtocol.PkiVerificationData;
import org.dash.wallet.common.payments.bip70.PaymentProtocolException;
import org.dash.wallet.common.payments.bip70.PaymentSession;
import org.dash.wallet.common.data.PaymentIntent;
import org.dash.wallet.common.payments.parsers.AddressNetwork;
import org.dash.wallet.common.payments.parsers.AddressUtils;
import org.dash.wallet.common.payments.parsers.PaymentURI;
import org.dash.wallet.common.util.AddressUtil;
import org.dash.wallet.common.util.Base43;
import org.dash.wallet.common.util.Io;
import org.dash.wallet.common.util.LogPrivacy;
import org.dash.wallet.common.util.Qr;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


import de.schildbach.wallet.Constants;
import de.schildbach.wallet.data.InvitationLinkData;
import static org.dash.wallet.common.util.Constants.DASH_SCHEME;
import static org.dash.wallet.common.util.Constants.ANYPAY_SCHEME;
import org.dash.wallet.common.util.AddressUtil;
import org.dash.wallet.common.util.Io;
import de.schildbach.wallet.ui.send.SendCoinsActivity;
import org.dash.wallet.common.data.PaymentIntent;

import de.schildbach.wallet_test.R;

/**
 * @author Andreas Schildbach
 */
public abstract class InputParser {
    private static final Logger log = LoggerFactory.getLogger(InputParser.class);

    public abstract static class StringInputParser extends InputParser {
        private final String input;

        public StringInputParser(final String input, boolean supportAnypayUrls) {
            if (supportAnypayUrls) {
                // replaces Anypay scheme with the Dash one
                // ie "pay:?r=https://(...)" become "dash:?r=https://(...)"
                if (input.startsWith(ANYPAY_SCHEME + ":")) {
                    this.input = input.replaceFirst(ANYPAY_SCHEME, DASH_SCHEME);
                    return;
                }
            }
            this.input = input;
        }

        @Override
        public void parse() {
            final String serializedRequestPrefix = DASH_SCHEME.toUpperCase(Locale.ROOT) + ":-";
            if (input.startsWith(serializedRequestPrefix)) {
                try {
                    // The payload starts right after the prefix ("DASH:-" is 6 characters; the
                    // inherited offset of 9 was Bitcoin's "BITCOIN:-" and dropped 3 characters,
                    // and threw on a shorter input).
                    final byte[] serializedPaymentRequest =
                            Base43.decode(input.substring(serializedRequestPrefix.length()));

                    parseAndHandlePaymentRequest(serializedPaymentRequest);
                } catch (final IllegalArgumentException x) {
                    log.info("error while decoding request", x);

                    error(x, R.string.input_parser_io_error, x.getMessage());
                } catch (final PaymentProtocolException.PkiVerificationException x) {
                    log.info("got unverifiable payment request: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_unverifyable_paymentrequest, x.getMessage());
                } catch (final PaymentProtocolException x) {
                    log.info("got invalid payment request: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_paymentrequest, x.getMessage());
                }
            } else if (input.regionMatches(true, 0, DASH_SCHEME + ":", 0, DASH_SCHEME.length() + 1)) {
                // URI schemes are case-insensitive (RFC 3986), as PaymentURI reads them.
                try {
                    final PaymentURI bitcoinUri = new PaymentURI(null, input);
                    final String address = AddressUtil.getCorrectAddress(bitcoinUri, Constants.ADDRESS_NETWORK);
                    if (address != null
                            && !Constants.ADDRESS_NETWORK.acceptsVersion(AddressUtils.decode(address).getVersion()))
                        throw new PaymentURI.ParseException("mismatched network");

                    handlePaymentIntent(PaymentIntent.fromPaymentUri(bitcoinUri));
                } catch (final PaymentURI.ParseException x) {
                    if (!tryFindAnyMatch(input)) {
                        log.info("got invalid bitcoin uri of {} chars: {}", input.length(), x.getClass().getSimpleName());
                        error(x, R.string.input_parser_invalid_bitcoin_uri, input);
                    }
                }
            } else if (PATTERN_BITCOIN_ADDRESS.matcher(input).matches()) {
                try {
                    final Address address = Address.fromString(Constants.NETWORK_PARAMETERS, input);

                    handlePaymentIntent(PaymentIntent.fromAddress(address.toBase58(), null));
                } catch (final AddressFormatException x) {
                    log.info("got invalid address: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_address);
                }
            } else if (PATTERN_DASH_IDENTITY.matcher(input).matches()) {
                try {
                    handlePaymentIntent(PaymentIntent.fromUserId(input));
                } catch (final AddressFormatException x) {
                    log.info("got invalid dash identity: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_address);
                }
            } else if (PATTERN_DUMPED_PRIVATE_KEY_UNCOMPRESSED.matcher(input).matches()
                    || PATTERN_DUMPED_PRIVATE_KEY_COMPRESSED.matcher(input).matches()) {
                try {
                    final PrefixedChecksummedBytes key = DumpedPrivateKey.fromBase58(Constants.NETWORK_PARAMETERS,
                            input);

                    handlePrivateKey(key);
                } catch (final AddressFormatException x) {
                    log.info("got invalid address: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_address);
                }
            } else if (PATTERN_BIP38_PRIVATE_KEY.matcher(input).matches()) {
                try {
                    final PrefixedChecksummedBytes key = BIP38PrivateKey.fromBase58(Constants.NETWORK_PARAMETERS,
                            input);

                    handlePrivateKey(key);
                } catch (final AddressFormatException x) {
                    log.info("got invalid address: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_address);
                }
            } else if (PATTERN_TRANSACTION.matcher(input).matches()) {
                try {
                    final Transaction tx = new Transaction(Constants.NETWORK_PARAMETERS,
                            Qr.INSTANCE.decodeDecompressBinary(input));

                    handleDirectTransaction(tx);
                } catch (final IOException x) {
                    log.info("i/o error while fetching transaction", x);

                    error(x, R.string.input_parser_invalid_transaction, x.getMessage());
                } catch (final ProtocolException x) {
                    log.info("got invalid transaction", x);

                    error(x, R.string.input_parser_invalid_transaction, x.getMessage());
                }
            } else if (!tryFindAnyMatch(input)) {
                cannotClassify(input);
            }
        }

        private boolean tryFindAnyMatch(String input) {
            Matcher matcher = PATTERN_BITCOIN_ADDRESS.matcher(input);

            if (matcher.find() && matcher.group(0) != null) {
                try {
                    String addressStr = matcher.group(0);
                    assert addressStr != null;
                    final Address address = Address.fromString(Constants.NETWORK_PARAMETERS, addressStr);
                    PaymentIntent intent = PaymentIntent.fromAddress(address.toBase58(), null);
                    intent.shouldConfirmAddress = true;

                    handlePaymentIntent(intent);
                } catch (final AddressFormatException x) {
                    log.info("got invalid address: {}", x.getClass().getSimpleName());
                    error(x, R.string.input_parser_invalid_address);
                }

                return true;
            }

            return false;
        }

        protected void handlePrivateKey(final PrefixedChecksummedBytes key) {
            final Address address = Address.fromKey(Constants.NETWORK_PARAMETERS,
                    ((DumpedPrivateKey) key).getKey());

            handlePaymentIntent(PaymentIntent.fromAddress(address.toBase58(), null));
        }
    }

    public abstract static class BinaryInputParser extends InputParser {
        private final String inputType;
        private final byte[] input;

        public BinaryInputParser(final String inputType, final byte[] input) {
            this.inputType = inputType;
            this.input = input;
        }

        @Override
        public void parse() {
            if (Constants.MIMETYPE_TRANSACTION.equals(inputType)) {
                try {
                    final Transaction tx = new Transaction(Constants.NETWORK_PARAMETERS, input);

                    handleDirectTransaction(tx);
                } catch (final VerificationException x) {
                    log.info("got invalid transaction", x);

                    error(x, R.string.input_parser_invalid_transaction, x.getMessage());
                }
            } else if (PaymentProtocol.MIMETYPE_PAYMENTREQUEST.equals(inputType)) {
                try {
                    parseAndHandlePaymentRequest(input);
                } catch (final PaymentProtocolException.PkiVerificationException x) {
                    log.info("got unverifiable payment request: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_unverifyable_paymentrequest, x.getMessage());
                } catch (final PaymentProtocolException x) {
                    log.info("got invalid payment request: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_paymentrequest, x.getMessage());
                }
            } else {
                cannotClassify(inputType);
            }
        }

        @Override
        protected final void handleDirectTransaction(final Transaction transaction) throws VerificationException {
            throw new UnsupportedOperationException();
        }
    }

    public abstract static class StreamInputParser extends InputParser {
        private final String inputType;
        private final InputStream is;

        public StreamInputParser(final String inputType, final InputStream is) {
            this.inputType = inputType;
            this.is = is;
        }

        @Override
        public void parse() {
            if (PaymentProtocol.MIMETYPE_PAYMENTREQUEST.equals(inputType)) {
                ByteArrayOutputStream baos = null;

                try {
                    baos = new ByteArrayOutputStream();
                    Io.copy(is, baos);
                    parseAndHandlePaymentRequest(baos.toByteArray());
                } catch (final IOException x) {
                    log.info("i/o error while fetching payment request", x);

                    error(x, R.string.input_parser_io_error, x.getMessage());
                } catch (final PaymentProtocolException.PkiVerificationException x) {
                    log.info("got unverifiable payment request: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_unverifyable_paymentrequest, x.getMessage());
                } catch (final PaymentProtocolException x) {
                    log.info("got invalid payment request: {}", x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_paymentrequest, x.getMessage());
                } finally {
                    try {
                        if (baos != null)
                            baos.close();
                    } catch (IOException x) {
                        log.info("could not close the payment request stream: {}", x.getClass().getSimpleName());
                    }

                    try {
                        is.close();
                    } catch (IOException x) {
                        log.info("could not close the payment request stream: {}", x.getClass().getSimpleName());
                    }
                }
            } else {
                cannotClassify(inputType);
            }
        }

        @Override
        protected final void handleDirectTransaction(final Transaction transaction) throws VerificationException {
            throw new UnsupportedOperationException();
        }
    }

    public abstract static class WalletUriParser extends InputParser {
        private final Uri input;

        public WalletUriParser(final Uri input) {
            this.input = input;
        }

        @Override
        public void parse() {
            WalletUri walletUri;
            try {
                walletUri = WalletUri.parse(input);
            } catch (PaymentURI.ParseException x) {
                log.info("got invalid dashwallet uri {}: {}", InvitationLinkData.describeForLog(input), x.getClass().getSimpleName());

                error(x, R.string.input_parser_invalid_bitcoin_uri, input);
                return;
            }

            if (walletUri.isPaymentUri()) {
                PaymentURI bitcoinUri;
                try {
                    bitcoinUri = walletUri.toBitcoinUri();
                    handlePaymentIntent(PaymentIntent.fromPaymentUri(bitcoinUri), walletUri.forceInstantSend());
                } catch (PaymentURI.ParseException x) {
                    log.info("got invalid dashwallet uri {}: {}", InvitationLinkData.describeForLog(input), x.getClass().getSimpleName());

                    error(x, R.string.input_parser_invalid_bitcoin_uri, input);
                }
            } else if (walletUri.isMasterPublicKeyRequest()) {
                handleMasterPublicKeyRequest(walletUri.getSender());
            } else if (walletUri.isAddressRequest()) {
                handleAddressRequest(walletUri.getSender());
            } else {
                cannotClassify(input.toString());
            }
        }

        protected abstract void handleMasterPublicKeyRequest(String sender);
        protected abstract void handleAddressRequest(String sender);

        @Override
        protected void handleDirectTransaction(final Transaction transaction) throws VerificationException {
            throw new UnsupportedOperationException();
        }

        @Override
        protected void handlePaymentIntent(PaymentIntent paymentIntent) {
            handlePaymentIntent(paymentIntent, false);
        }

        protected abstract void handlePaymentIntent(PaymentIntent paymentIntent, boolean forceInstantSend);
    }

    public abstract void parse();

    protected final void parseAndHandlePaymentRequest(final byte[] serializedPaymentRequest)
            throws PaymentProtocolException {
        final PaymentIntent paymentIntent = parsePaymentRequest(serializedPaymentRequest);

        handlePaymentIntent(paymentIntent);
    }

    public static PaymentIntent parsePaymentRequest(final byte[] serializedPaymentRequest)
            throws PaymentProtocolException {
        try {
            if (serializedPaymentRequest.length > 50000)
                throw new PaymentProtocolException("payment request too big: " + serializedPaymentRequest.length);

            final Protos.PaymentRequest paymentRequest = Protos.PaymentRequest.parseFrom(serializedPaymentRequest);

            final String pkiName;
            final String pkiCaName;
            if (!"none".equals(paymentRequest.getPkiType())) {
                final KeyStore keystore = new TrustStoreLoader.DefaultTrustStoreLoader().getKeyStore();
                final PkiVerificationData verificationData = PaymentProtocol.verifyPaymentRequestPki(paymentRequest,
                        keystore);
                pkiName = verificationData.displayName;
                pkiCaName = verificationData.rootAuthorityName;
            } else {
                pkiName = null;
                pkiCaName = null;
            }

            final PaymentSession paymentSession = PaymentProtocol.parsePaymentRequest(paymentRequest);

            if (paymentSession.isExpired())
                throw new PaymentProtocolException.Expired("payment details expired: current time " + new Date()
                        + " after expiry time " + paymentSession.getExpires());

            if (!isSameNetwork(paymentSession.getNetworkParameters(), Constants.NETWORK_PARAMETERS))
                throw new PaymentProtocolException.InvalidNetwork(
                        "cannot handle payment request network: " + paymentSession.getNetworkParameters());

            final ArrayList<PaymentIntent.Output> outputs = new ArrayList<PaymentIntent.Output>(1);
            for (final PaymentProtocol.Output output : paymentSession.getOutputs())
                outputs.add(PaymentIntent.Output.valueOf(output));

            final String memo = paymentSession.getMemo();

            final String paymentUrl = paymentSession.getPaymentUrl();

            final byte[] merchantData = paymentSession.getMerchantData();

            final byte[] paymentRequestHash = Hashing.sha256().hashBytes(serializedPaymentRequest).asBytes();

            final PaymentIntent paymentIntent = new PaymentIntent(PaymentIntent.Standard.BIP70, pkiName, pkiCaName,
                    outputs.toArray(new PaymentIntent.Output[0]), memo, paymentUrl, merchantData, null,
                    paymentRequestHash, paymentSession.getExpires(), null, null);

            if (paymentIntent.hasPaymentUrl() && !paymentIntent.isSupportedPaymentUrl())
                throw new PaymentProtocolException.InvalidPaymentURL(
                        "cannot handle payment url: " + LogPrivacy.url(paymentIntent.paymentUrl));

            return paymentIntent;
        } catch (final InvalidProtocolBufferException x) {
            throw new PaymentProtocolException(x);
        } catch (final UninitializedMessageException x) {
            throw new PaymentProtocolException(x);
        } catch (final FileNotFoundException x) {
            throw new RuntimeException(x);
        } catch (final KeyStoreException x) {
            throw new RuntimeException(x);
        }
    }

    /**
     * Whether the neutral BIP70 session network denotes the same network as the wallet's dashj
     * parameters. Compared via {@link AddressNetwork#fromId(String)} (which maps devnet ids
     * {@code org.dash.dev.*} to the devnet descriptor) — a direct {@code equals} between the two
     * types would always be false.
     */
    public static boolean isSameNetwork(final AddressNetwork sessionNetwork, final NetworkParameters walletParams) {
        return sessionNetwork.equals(AddressNetwork.fromId(walletParams.getId()));
    }

    protected abstract void handlePaymentIntent(PaymentIntent paymentIntent);

    protected abstract void handleDirectTransaction(Transaction transaction) throws VerificationException;

    protected abstract void error(Exception x, int messageResId, Object... messageArgs);

    protected void cannotClassify(final String input) {
        // Never the input: an unrecognised scan or paste can be an invite link or a private key.
        log.info("cannot classify input ({} chars)", input != null ? input.length() : 0);

        error(null, R.string.input_parser_cannot_classify, input);
    }

    private static final Pattern PATTERN_BITCOIN_ADDRESS = Pattern
            .compile("[" + new String(Base58.ALPHABET) + "]{20,40}");
    private static final Pattern PATTERN_DUMPED_PRIVATE_KEY_UNCOMPRESSED = Pattern
            .compile((Constants.NETWORK_PARAMETERS.getId().equals(NetworkParameters.ID_MAINNET) ? "7" : "9") + "["
                    + new String(Base58.ALPHABET) + "]{50}");
    private static final Pattern PATTERN_DUMPED_PRIVATE_KEY_COMPRESSED = Pattern
            .compile((Constants.NETWORK_PARAMETERS.getId().equals(NetworkParameters.ID_MAINNET) ? "X" : "c") + "["
                    + new String(Base58.ALPHABET) + "]{51}");
    private static final Pattern PATTERN_BIP38_PRIVATE_KEY = Pattern
            .compile("6P" + "[" + new String(Base58.ALPHABET) + "]{56}");
    private static final Pattern PATTERN_TRANSACTION = Pattern
            .compile("[0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ$\\*\\+\\-\\.\\/\\:]{100,}");
    private static final Pattern PATTERN_DASH_IDENTITY = Pattern
            .compile("[" + new String(Base58.ALPHABET) + "]{43,44}");
}
