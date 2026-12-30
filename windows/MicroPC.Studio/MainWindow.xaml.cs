using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using NAudio.Wave;
using System.Text.RegularExpressions;

namespace MicroPC.Studio;

public partial class MainWindow : Window
{
    private UsbAudioReceiver? _receiver;
    private int _selectedOutputDevice;
    private bool _loadingDevices;
    private bool UseBluetooth => TransportBox.SelectedIndex == 1;

    public MainWindow()
    {
        InitializeComponent();
        LoadOutputDevices();
        TransportBox_SelectionChanged(this, null!);
    }

    private void LoadOutputDevices()
    {
        _loadingDevices = true;
        OutputDeviceBox.Items.Clear();
        int count = WaveOut.DeviceCount;
        int cableIndex = -1;
        for (int i = 0; i < count; i++)
        {
            var caps = WaveOut.GetCapabilities(i);
            var item = new ComboBoxItem { Content = $"{i}: {caps.ProductName}", Tag = i };
            OutputDeviceBox.Items.Add(item);
            if (caps.ProductName.Contains("CABLE Input", StringComparison.OrdinalIgnoreCase))
                cableIndex = i;
        }
        if (cableIndex >= 0)
        {
            OutputDeviceBox.SelectedIndex = cableIndex;
            _selectedOutputDevice = cableIndex;
            OutputStatus.Text = "VB-Audio Virtual Cable detectado y seleccionado.";
        }
        else
        {
            _selectedOutputDevice = -1;
            OutputStatus.Text = count == 0
                ? "Windows no informa dispositivos WaveOut disponibles."
                : "No se detectó VB-Audio Virtual Cable. Selecciona una salida manualmente; no se usará una salida por defecto.";
        }
        _loadingDevices = false;
    }

    private void TransportBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (BluetoothAddressBox is null) return;
        bool bluetooth = UseBluetooth;
        BluetoothAddressBox.IsEnabled = bluetooth && (ConnectButton?.IsEnabled ?? true);
        ConnectionTitle.Text = bluetooth ? "Conexión Bluetooth Classic" : "Conexión USB mediante ADB";
        ConnectionDetails.Text = bluetooth
            ? "Empareja el teléfono con Windows e introduce la MAC Bluetooth del teléfono. El servicio SPP se resolverá mediante SDP."
            : "Conecta el teléfono por USB, activa Depuración USB y abre MicroPC Studio en Android.";
        if (ConnectButton is not null) ConnectButton.Content = bluetooth ? "CONECTAR BT" : "CONECTAR USB";
    }

    private void OutputDeviceBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_loadingDevices || OutputDeviceBox.SelectedItem is not ComboBoxItem item || item.Tag is not int index) return;
        _selectedOutputDevice = index;
        OutputStatus.Text = "Destino seleccionado. Se aplicará en la próxima conexión.";
    }

    private async void ConnectButton_Click(object sender, RoutedEventArgs e)
    {
        string pin = PinBox.Text.Trim();
        if (pin.Length != 6 || pin.Any(c => c is < '0' or > '9'))
        {
            MessageBox.Show(this, "Introduce el PIN de 6 dígitos que muestra MicroPC Studio en Android.",
                "PIN no válido", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }

        string? bluetoothAddress = null;
        if (UseBluetooth)
        {
            string raw = Regex.Replace(BluetoothAddressBox.Text.Trim(), "[^0-9A-Fa-f]", "").ToUpperInvariant();
            if (raw.Length != 12)
            {
                MessageBox.Show(this, "Introduce la MAC Bluetooth del teléfono en formato AA:BB:CC:DD:EE:FF.",
                    "Dirección Bluetooth no válida", MessageBoxButton.OK, MessageBoxImage.Warning);
                return;
            }
            bluetoothAddress = string.Join(":", Enumerable.Range(0, 6).Select(i => raw.Substring(i * 2, 2)));
        }

        if (_selectedOutputDevice < 0)
        {
            MessageBox.Show(this, "Selecciona un dispositivo de salida. Para usarlo como micrófono en otras aplicaciones, instala VB-Audio Virtual Cable y elige CABLE Input.",
                "Falta seleccionar salida", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }

        SetConnecting(true);
        var receiver = new UsbAudioReceiver(pin, _selectedOutputDevice,
            message => Dispatcher.Invoke(() => SetStatus(message)),
            config => Dispatcher.Invoke(() =>
            {
                RateText.Text = $"{config.SampleRate / 1000.0:0.0} kHz";
                FormatText.Text = config.Codec switch
                {
                    ProtocolV1.CodecPcm16 => "PCM16 · mono",
                    ProtocolV1.CodecPcm24 => "PCM24 · mono",
                    ProtocolV1.CodecImaAdpcm => "IMA ADPCM",
                    _ => "Desconocido"
                };
                DeviceText.Text = $"Sesión autenticada · ID {config.SessionId}";
                EngineStatus.Text = "MOTOR DE AUDIO ACTIVO";
                OutputStatus.Text = "Audio en tiempo real dirigido al dispositivo seleccionado.";
            }),
            (level, peak, dropped, lost, latency, clipping) => Dispatcher.Invoke(() =>
            {
                LevelText.Text = $"Nivel {level:0.0} dBFS · Pico {peak:0.0} dBFS" + (clipping ? " · CLIPPING" : "");
                LevelBar.Value = Math.Clamp(level + 60, 0, 60);
                DroppedText.Text = dropped.ToString();
                LossText.Text = lost.ToString();
                LatencyText.Text = latency >= 0 ? $"{latency:0} ms*" : "Calculando…";
            }), UseBluetooth, bluetoothAddress);
        _receiver = receiver;

        try
        {
            await Task.Run(receiver.Run);
            SetStatus("Desconectado.");
        }
        catch (Exception ex)
        {
            SetStatus("Error de conexión.");
            MessageBox.Show(this, ex.Message, "MicroPC Studio", MessageBoxButton.OK, MessageBoxImage.Error);
        }
        finally
        {
            receiver.Dispose();
            _receiver = null;
            SetConnecting(false);
            RateText.Text = "—";
            FormatText.Text = "—";
            DeviceText.Text = "Dispositivo Android: —";
            EngineStatus.Text = "MOTOR DE AUDIO INACTIVO";
            LevelText.Text = "Sin señal";
            LevelBar.Value = 0;
            LatencyText.Text = "—";
        }
    }

    private void DisconnectButton_Click(object sender, RoutedEventArgs e)
    {
        _receiver?.RequestStop();
        DisconnectButton.IsEnabled = false;
        SetStatus("Solicitando cierre ordenado…");
    }

    private void SetConnecting(bool connecting)
    {
        ConnectButton.IsEnabled = !connecting;
        DisconnectButton.IsEnabled = connecting;
        PinBox.IsEnabled = !connecting;
        TransportBox.IsEnabled = !connecting;
        BluetoothAddressBox.IsEnabled = !connecting && UseBluetooth;
        OutputDeviceBox.IsEnabled = !connecting;
        if (!connecting)
        {
            StatusDot.Fill = new SolidColorBrush(Color.FromRgb(146, 150, 160));
            StatusBadge.Text = "DESCONECTADO";
            ConnectionTitle.Text = "Ningún teléfono conectado";
            ConnectionDetails.Text = "Conecta el teléfono por USB y vuelve a intentarlo.";
        }
    }

    private void SetStatus(string message)
    {
        ConnectionTitle.Text = message;
        bool active = message.Contains("Recibiendo", StringComparison.OrdinalIgnoreCase);
        bool disconnected = message.Contains("Desconectado", StringComparison.OrdinalIgnoreCase);
        StatusBadge.Text = active ? "AUDIO ACTIVO" :
            message.Contains("autenticado", StringComparison.OrdinalIgnoreCase) ? "AUTENTICADO" :
            disconnected ? "DESCONECTADO" : "CONECTANDO";
        StatusDot.Fill = active
            ? new SolidColorBrush(Color.FromRgb(34, 197, 94))
            : disconnected ? new SolidColorBrush(Color.FromRgb(146, 150, 160))
            : new SolidColorBrush(Color.FromRgb(234, 179, 8));
        ConnectionDetails.Text = message;
    }
}
