using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using NAudio.Wave;

namespace MicroPC.Studio;

public partial class MainWindow : Window
{
    private UsbAudioReceiver? _receiver;
    private CancellationTokenSource? _cancel;
    private int _selectedOutputDevice;
    private bool _loadingDevices;

    public MainWindow()
    {
        InitializeComponent();
        LoadOutputDevices();
    }

    private void LoadOutputDevices()
    {
        _loadingDevices = true;
        OutputDeviceBox.Items.Clear();
        int count = WaveOut.DeviceCount;
        for (int i = 0; i < count; i++)
        {
            var caps = WaveOut.GetCapabilities(i);
            var item = new ComboBoxItem { Content = $"{i}: {caps.ProductName}", Tag = i };
            OutputDeviceBox.Items.Add(item);
            if (caps.ProductName.Contains("CABLE Input", StringComparison.OrdinalIgnoreCase))
                OutputDeviceBox.SelectedIndex = i;
        }
        if (OutputDeviceBox.SelectedIndex < 0 && count > 0) OutputDeviceBox.SelectedIndex = 0;
        if (count == 0)
        {
            OutputDeviceBox.Items.Add(new ComboBoxItem { Content = "No se detectaron dispositivos de salida", IsEnabled = false });
            OutputDeviceBox.SelectedIndex = 0;
            OutputStatus.Text = "Windows no informa dispositivos WaveOut disponibles.";
        }
        _selectedOutputDevice = Math.Max(0, OutputDeviceBox.SelectedIndex);
        _loadingDevices = false;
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

        SetConnecting(true);
        _cancel = new CancellationTokenSource();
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
            (level, peak, dropped) => Dispatcher.Invoke(() =>
            {
                LevelText.Text = $"Nivel {level:0.0} dBFS · Pico {peak:0.0} dBFS";
                LevelBar.Value = Math.Clamp(level + 60, 0, 60);
                DroppedText.Text = dropped.ToString();
            }));
        _receiver = receiver;

        try
        {
            await Task.Run(() => receiver.Run(), _cancel.Token);
            SetStatus("Conexión finalizada.");
        }
        catch (OperationCanceledException)
        {
            SetStatus("Desconectado.");
        }
        catch (Exception) when (_cancel?.IsCancellationRequested == true)
        {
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
            _cancel.Dispose();
            _cancel = null;
            SetConnecting(false);
            RateText.Text = "—";
            FormatText.Text = "—";
            DeviceText.Text = "Dispositivo Android: —";
            EngineStatus.Text = "MOTOR DE AUDIO INACTIVO";
            LevelText.Text = "Sin señal";
            LevelBar.Value = 0;
        }
    }

    private void DisconnectButton_Click(object sender, RoutedEventArgs e)
    {
        _receiver?.Dispose();
        _cancel?.Cancel();
        SetStatus("Cerrando conexión…");
    }

    private void SetConnecting(bool connecting)
    {
        ConnectButton.IsEnabled = !connecting;
        DisconnectButton.IsEnabled = connecting;
        PinBox.IsEnabled = !connecting;
        OutputDeviceBox.IsEnabled = !connecting;
        if (!connecting)
        {
            StatusDot.Fill = new SolidColorBrush(Color.FromRgb(146, 150, 160));
            StatusBadge.Text = "DESCONECTADO";
            ConnectionTitle.Text = "Ningún teléfono conectado";
        }
    }

    private void SetStatus(string message)
    {
        ConnectionTitle.Text = message;
        StatusBadge.Text = message.Contains("Recibiendo", StringComparison.OrdinalIgnoreCase)
            ? "AUDIO ACTIVO" : message.Contains("autenticado", StringComparison.OrdinalIgnoreCase)
                ? "AUTENTICADO" : "CONECTANDO";
        StatusDot.Fill = message.Contains("Recibiendo", StringComparison.OrdinalIgnoreCase)
            ? new SolidColorBrush(Color.FromRgb(34, 197, 94))
            : new SolidColorBrush(Color.FromRgb(234, 179, 8));
        ConnectionDetails.Text = message;
    }
}
